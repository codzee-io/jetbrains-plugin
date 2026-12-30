package io.codzee.review.git

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

/** Real temporary git repositories: a bare "remote" and a clone of it. */
class TestRepos {
    private val roots = mutableListOf<File>()

    fun folder(): Path = Files.createTempDirectory("codzee-git-").toRealPath().also { roots += it.toFile() }

    fun delete() = roots.forEach { it.deleteRecursively() }

    /** One commit on [branch], already pushed. Copied from a prepared pair, since making one takes many git calls. */
    fun make(branch: String = "main", remote: Boolean = true): TestRepo {
        val base = folder()
        val prepared = synchronized(templates) { templates.getOrPut(branch) { prepare(branch) } }
        prepared.toFile().copyRecursively(base.toFile(), overwrite = true)
        val repo = TestRepo(base, base.resolve("work"))
        if (remote) repo.git("remote", "set-url", "origin", base.resolve("remote.git").toString())
        else repo.git("remote", "remove", "origin")
        return repo
    }

    private companion object {
        val templates = mutableMapOf<String, Path>()

        fun prepare(branch: String): Path {
            val base = Files.createTempDirectory("codzee-template-").toRealPath()
            Runtime.getRuntime().addShutdownHook(Thread { base.toFile().deleteRecursively() })
            git(base, "init", "-q", "--bare", "-b", branch, "remote.git")
            git(base, "clone", "-q", base.resolve("remote.git").toString(), "work")
            val repo = TestRepo(base, base.resolve("work"))
            repo.git("config", "user.name", "Test")
            repo.git("config", "user.email", "test@example.com")
            repo.git("checkout", "-q", "-B", branch)
            repo.put("a.txt", "one\ntwo\n")
            repo.put("keep.txt", "keep\n")
            repo.put(".gitignore", "ignored.log\n")
            repo.commit("base")
            repo.git("push", "-q", "-u", "origin", branch)
            repo.git("remote", "set-head", "origin", "-a")
            return base
        }
    }
}

class TestRepo(val base: Path, val work: Path) {
    /** The commit already on the remote. */
    val baseSha: String by lazy { git("rev-parse", "origin/HEAD^{commit}").trim() }
    fun git(vararg args: String): String = git(work, *args)
    fun put(path: String, content: String) = put(path, content.toByteArray())
    fun put(path: String, content: ByteArray) = work.resolve(path).run { parent.createDirectories(); writeBytes(content) }
    fun commit(message: String) { git("add", "."); git("commit", "-q", "-m", message) }
    fun head(): String = git("rev-parse", "HEAD").trim()
}

fun git(cwd: Path, vararg args: String, input: String = ""): String {
    val p = ProcessBuilder(listOf("git", "-c", "core.autocrlf=false") + args).directory(cwd.toFile()).redirectErrorStream(true).start()
    p.outputStream.use { it.write(input.toByteArray()) }
    val out = p.inputStream.readAllBytes().decodeToString()
    check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
    return out
}
