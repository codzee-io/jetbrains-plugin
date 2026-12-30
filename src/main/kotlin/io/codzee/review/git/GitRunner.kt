package io.codzee.review.git

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class GitResult(val code: Int, val stdout: ByteArray) {
    val text: String get() = stdout.toString(Charsets.UTF_8)
}

class GitMissing : Exception()

/** Runs git with these arguments in this folder. A non-zero exit is a result, not an error. */
fun interface GitRunner {
    @Throws(GitMissing::class)
    fun run(args: List<String>, cwd: Path): GitResult
}

/** Runs the git program directly, never through a shell. [environment] is the user's shell environment. */
class ProcessGitRunner(
    private val environment: () -> Map<String, String> = { System.getenv() },
    private val program: String = "git",
) : GitRunner {
    override fun run(args: List<String>, cwd: Path): GitResult {
        val env = environment()
        val builder = ProcessBuilder(listOf(find(env)) + args).directory(cwd.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            clear()
            putAll(env)
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_OPTIONAL_LOCKS", "0")
        }
        val process = try {
            builder.start()
        } catch (e: IOException) {
            // A folder that is gone also fails to start; only a missing program means there is no git.
            if (cwd.toFile().isDirectory) throw GitMissing()
            return GitResult(FAILED, ByteArray(0))
        }
        try {
            process.outputStream.close()
            val output = CompletableFuture.supplyAsync { process.inputStream.readCapped() }
            val code = process.waitFor()
            val bytes = output.get() ?: return GitResult(FAILED, ByteArray(0))
            return GitResult(code, bytes)
        } finally {
            process.destroyForcibly()
        }
    }

    /** ProcessBuilder looks for programs on the IDE's own PATH, which may lack git when started from the Dock. */
    private fun find(env: Map<String, String>): String {
        val path = env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value ?: return program
        val names = if (System.getProperty("os.name").startsWith("Windows")) listOf("$program.exe") else listOf(program)
        return path.split(java.io.File.pathSeparator).asSequence()
            // Never a relative entry: it would run a program from inside the project.
            .map { java.io.File(it) }.filter { it.isAbsolute }
            .flatMap { dir -> names.map { dir.resolve(it) } }
            .firstOrNull { it.isFile && it.canExecute() }?.path
            ?: throw GitMissing()
    }

    /** All of the output, or null when it is over the limit. Always reads to the end, so git can finish. */
    private fun InputStream.readCapped(): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var over = false
        while (true) {
            val n = try { read(buffer) } catch (_: IOException) { return null }
            if (n < 0) break
            if (out.size() + n > MAX_OUTPUT) over = true
            if (!over) out.write(buffer, 0, n)
        }
        return if (over) null else out.toByteArray()
    }

    private companion object {
        const val FAILED = 127
        const val MAX_OUTPUT = 32 * 1024 * 1024
    }
}
