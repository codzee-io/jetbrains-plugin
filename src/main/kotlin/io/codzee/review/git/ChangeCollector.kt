package io.codzee.review.git

import io.codzee.review.api.ReviewInput
import io.codzee.review.api.Scope
import io.codzee.review.api.SentFile
import io.codzee.review.api.requestJson
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

sealed interface Collected {
    /** [leftOut] names the files that weren't sent because they look like secrets. */
    class Changes(val root: Path, val input: ReviewInput, val leftOut: List<String>) : Collected
    data class Refused(val reason: String) : Collected
}

/**
 * Collects a developer's local changes with git. The rules, stated once:
 * - Colour, path quoting, fsmonitor, external diff tools, textconv and rename detection are off.
 * - Binary files are left out of the diff and the files: tracked ones by git's numstat, the rest by a NUL
 *   byte in the first 8 KB.
 * - Symbolic links and submodules are never sent: a link could point outside the repository.
 * - Files that look like secrets are never sent (looksLikeSecretFile).
 * - Untracked files that aren't ignored are added to the diff as new files.
 * - Paths are relative to the repository root, with forward slashes.
 * - Anything Codzee would refuse is refused here first, in plain words, before file contents are read where possible.
 */
class ChangeCollector(private val runner: GitRunner) {

    fun collect(cwd: Path, scope: Scope): Collected = try {
        collectFrom(open(cwd), scope)
    } catch (e: Refusal) {
        Collected.Refused(e.reason)
    }

    /** For each scope: null when there is something to review, else why not. */
    fun scopes(cwd: Path): Map<Scope, String?> = try {
        availability(open(cwd))
    } catch (e: Refusal) {
        Scope.entries.associateWith { e.reason }
    }

    /** The root of the repository this folder is in, or null when it isn't in one or git is missing. */
    fun root(cwd: Path): Path? = try {
        open(cwd).root
    } catch (_: Refusal) {
        null
    }

    private class Refusal(val reason: String) : Exception(reason)

    private inner class Repo(val root: Path) {
        fun git(vararg args: String): GitResult = run(root, *args)
    }

    private fun run(cwd: Path, vararg args: String): GitResult = try {
        runner.run(BASE_FLAGS + args, cwd)
    } catch (_: GitMissing) {
        throw Refusal("Git isn't installed or isn't on your PATH.")
    }

    private fun open(cwd: Path): Repo {
        val r = run(cwd, "rev-parse", "--show-toplevel")
        if (r.code != 0) throw Refusal("This folder isn't inside a git repository.")
        return Repo(Path.of(r.text.trim()))
    }

    private fun remotes(repo: Repo): List<String> = listOf("origin", "upstream").mapNotNull { name ->
        val r = repo.git("remote", "get-url", name)
        if (r.code == 0) cleanUrl(r.text.trim()).takeIf { it.isNotEmpty() && it.length <= MAX_PATH_CHARS } else null
    }

    /** The merge base of HEAD with the remote's default branch. */
    private fun base(repo: Repo): String {
        if (repo.git("rev-parse", "--verify", "--quiet", "HEAD^{commit}").code != 0) throw Refusal("This repository has no commits yet.")
        for (ref in listOf("origin/HEAD", "origin/main", "origin/master")) {
            val r = repo.git("merge-base", "HEAD", ref)
            val sha = r.text.trim()
            if (r.code == 0 && SHA.matches(sha)) return sha
        }
        if (repo.git("rev-parse", "--is-shallow-repository").text.trim() == "true") {
            throw Refusal("This is a shallow clone. Run git fetch --unshallow and try again.")
        }
        throw Refusal("Couldn't find the remote's default branch. Run git fetch and try again.")
    }

    private fun availability(repo: Repo): Map<Scope, String?> {
        if (remotes(repo).isEmpty()) return Scope.entries.associateWith { NO_REMOTE }
        val base = try {
            base(repo)
        } catch (e: Refusal) {
            return Scope.entries.associateWith { e.reason }
        }
        val count = repo.git("rev-list", "--count", "$base..HEAD")
        val commits = count.code == 0 && (count.text.trim().toIntOrNull() ?: 0) > 0
        val status = repo.git("status", "--porcelain", "-z")
        val dirty = status.code == 0 && status.stdout.isNotEmpty()
        return mapOf(
            Scope.ALL to if (commits || dirty) null else NO_CHANGES,
            Scope.COMMITTED to if (commits) null else "No commits on this branch yet",
            Scope.UNCOMMITTED to if (dirty) null else "No uncommitted changes",
        )
    }

    private class Changed(val path: String, val binary: Boolean)

    /** Changed paths between two states ([to] null means the working tree), without links and submodules. */
    private fun changedPaths(repo: Repo, from: String, to: String?): List<Changed> {
        val range = listOfNotNull(from, to, "--").toTypedArray()
        val numstat = repo.git("diff", "--numstat", "-z", *DIFF_FLAGS, *range)
        val raw = repo.git("diff", "--raw", "-z", *DIFF_FLAGS, *range)
        if (numstat.code != 0 || raw.code != 0) throw Refusal(CANT_READ)
        val special = mutableSetOf<String>()
        val tokens = raw.text.split('\u0000')
        var i = 0
        while (i + 1 < tokens.size) {
            val modes = RAW_MODES.find(tokens[i])?.destructured
            if (modes != null) {
                val (old, new) = modes
                if (old in SPECIAL_MODES || new in SPECIAL_MODES) special += tokens[i + 1]
                i++
            }
            i++
        }
        return numstat.text.split('\u0000').mapNotNull { record ->
            val (added, removed, path) = NUMSTAT.matchEntire(record)?.destructured ?: return@mapNotNull null
            if (path in special) null else Changed(path, added == "-" && removed == "-")
        }
    }

    private fun trackedDiff(repo: Repo, from: String, to: String?): String {
        val r = repo.git("diff", *DIFF_FLAGS, *listOfNotNull(from, to, "--").toTypedArray())
        if (r.code != 0) throw Refusal(CANT_READ)
        return r.text.split(SECTION_START).filter(::maySend).joinToString("")
    }

    /** Untracked files that aren't ignored and are ordinary text files, from an 8 KB probe only. */
    private fun untrackedPaths(repo: Repo): List<String> {
        val r = repo.git("ls-files", "--others", "--exclude-standard", "-z")
        if (r.code != 0) throw Refusal(CANT_READ)
        return r.text.split('\u0000').filter { it.isNotEmpty() && isTextFile(repo.root, it) }
    }

    private fun isTextFile(root: Path, path: String): Boolean = try {
        val file = root.resolve(path)
        attributes(file).isRegularFile && !startsBinary(file)
    } catch (_: IOException) {
        false
    } catch (_: InvalidPathException) {
        false
    }

    private sealed interface Read {
        class Text(val content: String?) : Read
        data object Skip : Read
    }

    private fun readWorking(root: Path, path: String): Read = try {
        val file = root.resolve(path)
        val attributes = attributes(file)
        when {
            attributes.isSymbolicLink -> Read.Skip
            !attributes.isRegularFile -> Read.Text(null)
            startsBinary(file) -> Read.Skip
            attributes.size() > MAX_BYTES -> throw Refusal(tooLarge(path))
            else -> Read.Text(Files.readAllBytes(file).toString(Charsets.UTF_8))
        }
    } catch (_: IOException) {
        Read.Text(null)
    } catch (_: InvalidPathException) {
        Read.Text(null)
    }

    private fun readHead(repo: Repo, path: String): Read {
        val size = repo.git("cat-file", "-s", "HEAD:$path")
        if (size.code != 0) return Read.Text(null)
        if ((size.text.trim().toLongOrNull() ?: 0) > MAX_BYTES) throw Refusal(tooLarge(path))
        val r = repo.git("show", "HEAD:$path")
        return when {
            r.code != 0 -> Read.Text(null)
            r.stdout.take(PROBE_BYTES).any { it == 0.toByte() } -> Read.Skip
            else -> Read.Text(r.text)
        }
    }

    private fun collectFrom(repo: Repo, scope: Scope): Collected.Changes {
        val remotes = remotes(repo)
        if (remotes.isEmpty()) throw Refusal(NO_REMOTE)
        val base = base(repo)
        availability(repo)[scope]?.let { throw Refusal(it) }

        // Which paths change, from git's listings alone: counted before any file is read.
        val from = if (scope == Scope.UNCOMMITTED) "HEAD" else base
        val to = if (scope == Scope.COMMITTED) "HEAD" else null
        val changed = changedPaths(repo, from, to)
        // For uncommitted changes the reviewer still needs the developer's own version of files committed since the base.
        val extra = if (scope == Scope.UNCOMMITTED) changedPaths(repo, base, "HEAD") else emptyList()
        val allUntracked = if (scope == Scope.COMMITTED) emptyList() else untrackedPaths(repo)

        val leftOut = ((changed + extra).map { it.path } + allUntracked).filter(::looksLikeSecretFile).distinct().sorted()
        val untracked = allUntracked.filterNot(::looksLikeSecretFile)
        val wanted = linkedSetOf<String>()
        (changed + extra).filter { !it.binary && !looksLikeSecretFile(it.path) }.mapTo(wanted) { it.path }
        wanted += untracked
        if (wanted.size > MAX_FILES) throw Refusal("Too many changed files to review at once ($MAX_FILES at most).")
        wanted.firstOrNull { it.length > MAX_PATH_CHARS }?.let {
            throw Refusal("A file path is too long to review (over $MAX_PATH_CHARS characters): ${it.take(60)}...")
        }

        val contents = mutableMapOf<String, String>()
        val diff = StringBuilder(trackedDiff(repo, from, to))
        for (path in untracked) {
            val content = (readWorking(repo.root, path) as? Read.Text)?.content
            if (content == null) {
                wanted -= path
                continue
            }
            contents[path] = content
            diff.append(newFileDiff(path, content))
        }
        if (diff.length > MAX_DIFF_CHARS) {
            throw Refusal("These changes are too large to review (over 400,000 characters of diff). Review fewer files at a time.")
        }

        val files = wanted.mapNotNull { path ->
            contents[path]?.let { return@mapNotNull SentFile(path, it) }
            when (val read = if (scope == Scope.COMMITTED) readHead(repo, path) else readWorking(repo.root, path)) {
                is Read.Text -> SentFile(path, read.content)
                Read.Skip -> null
            }
        }
        if (diff.isBlank() && files.isEmpty()) {
            throw Refusal(if (leftOut.isEmpty()) NO_CHANGES else "$NO_CHANGES. Files that look like they hold secrets are never sent: ${leftOut.joinToString(", ")}.")
        }
        val input = ReviewInput(remotes, scope, base, diff.toString(), files)
        if (requestJson(input).toByteArray().size > MAX_BYTES) {
            throw Refusal("These changes are too large to send for review (over 5 MB). Review fewer files at a time.")
        }
        return Collected.Changes(repo.root, input, leftOut)
    }

    private companion object {
        const val MAX_DIFF_CHARS = 400_000
        const val MAX_FILES = 300
        const val MAX_PATH_CHARS = 500
        const val MAX_BYTES = 5 * 1024 * 1024
        const val PROBE_BYTES = 8000

        const val NO_REMOTE = "This folder has no git remote"
        const val NO_CHANGES = "No changes to review"
        const val CANT_READ = "Couldn't read your changes from git."

        val BASE_FLAGS = listOf("-c", "core.quotepath=off", "-c", "color.ui=false", "-c", "core.fsmonitor=false", "--no-pager")

        // The prefixes are pinned: a user's diff.noprefix or diff.mnemonicPrefix would change the headers maySend reads.
        val DIFF_FLAGS = arrayOf("--no-color", "--no-ext-diff", "--no-textconv", "--no-renames", "--src-prefix=a/", "--dst-prefix=b/")

        val SPECIAL_MODES = setOf("120000", "160000")
        val SHA = Regex("[0-9a-fA-F]{40}(?:[0-9a-fA-F]{24})?")
        val RAW_MODES = Regex("""^:(\d+) (\d+) """)
        val NUMSTAT = Regex("""(\S+)\t(\S+)\t([\s\S]+)""")

        // Only \n ends a line in git's output; other line breaks can be part of the code.
        val LINES = setOf(RegexOption.MULTILINE, RegexOption.UNIX_LINES)
        val SECTION_START = Regex("^(?=diff --git )", LINES)
        val HEADER = Regex("""^diff --git "?a/(.+?)"? "?b/(.+?)"?$""", LINES)
        val NOT_TEXT = Regex(
            """^(?:Binary files .* differ|GIT binary patch|(?:(?:old|new|deleted file|new file) mode|index \S+) (?:120000|160000))$|^Subproject commit """,
            LINES,
        )

        /** Whether a diff section may be sent. One whose header can't be read may not. */
        fun maySend(section: String): Boolean {
            if (section.isBlank()) return true
            if (NOT_TEXT.containsMatchIn(section)) return false
            val (old, new) = HEADER.find(section)?.destructured ?: return false
            return !looksLikeSecretFile(old) && !looksLikeSecretFile(new)
        }

        /** Without a user name, password, query or fragment (git@host:path stays as it is). */
        fun cleanUrl(url: String): String =
            url.replace(Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/]*@"), "$1").replace(Regex("[?#].*$"), "")

        fun newFileDiff(path: String, content: String): String = buildString {
            append("diff --git a/$path b/$path\nnew file mode 100644\n")
            if (content.isEmpty()) return@buildString
            val lines = content.removeSuffix("\n").split("\n")
            append("--- /dev/null\n+++ b/$path\n@@ -0,0 +1${if (lines.size == 1) "" else ",${lines.size}"} @@\n")
            lines.forEach { append('+').append(it).append('\n') }
            if (!content.endsWith("\n")) append("\\ No newline at end of file\n")
        }

        fun tooLarge(path: String) = "$path is too large to review (over 5 MB)."

        fun attributes(file: Path): BasicFileAttributes =
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

        fun startsBinary(file: Path): Boolean =
            Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { s -> s.readNBytes(PROBE_BYTES).any { it == 0.toByte() } }
    }
}
