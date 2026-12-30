package io.codzee.review.git

import io.codzee.review.api.Scope
import io.codzee.review.api.requestJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.nio.file.Files
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/** What may leave the computer, and how much of it. */
class WhatIsSentTest : ChangeCollectorCase() {
    @Test fun `binary files are left out, tracked or not`() {
        val r = repos.make()
        r.put("img.bin", byteArrayOf(0, 1, 2, 3, 0, -1)); r.commit("bin")
        r.put("untracked.bin", byteArrayOf(0, 9, 9)); r.put("text.txt", "t\n")
        val i = input(r)
        assertEquals(listOf("text.txt"), paths(i))
        lacks(i.diff, "bin"); lacks(i.diff, "Binary files")
    }

    @Test fun `remotes are origin then upstream, without credentials, queries or fragments`() {
        val r = repos.make()
        r.put("n.txt", "n\n")
        val cases = mapOf(
            "https://user:secret@example.com/org/repo.git" to "https://example.com/org/repo.git",
            "https://x-access-token:abc@github.com/o/r.git" to "https://github.com/o/r.git",
            "ssh://user:pass@host.example/o/r.git" to "ssh://host.example/o/r.git",
            "https://u:p@ss@host.example/o/r.git" to "https://host.example/o/r.git",
            "https://host.example/o/r.git?token=abc#frag" to "https://host.example/o/r.git",
            "git@github.com:o/r.git" to "git@github.com:o/r.git",
        )
        r.git("remote", "add", "upstream", "x")
        for ((raw, clean) in cases) {
            r.git("remote", "set-url", "upstream", raw)
            assertEquals(listOf(r.git("remote", "get-url", "origin").trim(), clean), input(r).remotes)
        }
    }

    @Test fun `too many files is refused before any is read, and binaries don't count`() {
        val r = repos.make()
        for (n in 0..300) r.put("assets/img$n.png", byteArrayOf(0, 1, 2))
        r.put("a.txt", "one\ntwo\nedited\n")
        assertEquals(listOf("a.txt"), paths(input(r)))
        r.put("huge.txt", "y".repeat(6 * 1024 * 1024))
        for (n in 0 until 300) r.put("many/f$n.txt", "x\n")
        assertEquals("Too many changed files to review at once (300 at most).", reason(r.work))
    }

    @Test fun `size limits have their own reasons`() {
        val r = repos.make()
        r.put("big.txt", ("x".repeat(99) + "\n").repeat(4100))
        assertEquals("These changes are too large to review (over 400,000 characters of diff). Review fewer files at a time.", reason(r.work))
        r.work.resolve("big.txt").deleteExisting()
        r.put("big.bin", ByteArray(6 * 1024 * 1024) { if (it == 10) 0 else 1 }); r.put("n.txt", "n\n")
        assertEquals(listOf("n.txt"), paths(input(r)))
        r.put("huge.txt", "y".repeat(6 * 1024 * 1024))
        assertEquals("huge.txt is too large to review (over 5 MB).", reason(r.work))
    }

    @Test fun `a path over 500 characters is refused`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val r = repos.make()
        r.put("d/" + "a".repeat(255) + "/" + "b".repeat(250) + ".txt", "x\n")
        assertTrue(reason(r.work).contains("500 characters"))
    }

    @Test fun `links and submodules are never sent`() {
        val r = repos.make()
        val secret = r.base.resolve("secret.txt").also { it.writeText("TOPSECRET\n") }
        val linked = runCatching { Files.createSymbolicLink(r.work.resolve("link.txt"), secret) }.isSuccess
        assumeFalse(!linked)
        r.put("real.txt", "real\n")
        val untracked = input(r)
        assertEquals(listOf("real.txt"), paths(untracked))
        lacks(untracked.diff, "TOPSECRET"); lacks(untracked.diff, "link.txt")
        r.work.resolve("link.txt").deleteExisting()

        val target = git(r.work, "hash-object", "-w", "--stdin", input = "/etc/passwd").trim()
        r.git("update-index", "--add", "--cacheinfo", "120000,$target,link")
        r.git("update-index", "--add", "--cacheinfo", "160000,${r.head()},sub")
        r.git("add", "real.txt"); r.git("commit", "-q", "-m", "specials")
        for (scope in listOf(Scope.COMMITTED, Scope.ALL)) {
            val i = input(r, scope)
            assertEquals(listOf("real.txt"), paths(i))
            for (part in listOf("link", "Subproject", "passwd")) lacks(i.diff, part)
        }
    }

    @Test fun `secret-looking names`() {
        for (p in listOf(".envrc", ".env", ".env.local", ".env.production", "app/.env", "server.pem", "certs/tls.key", "store.p12", "keys/id_rsa", "id_ed25519", ".npmrc", ".netrc", ".git-credentials", "secrets/credentials.json", ".aws/credentials", "release.jks", "putty.ppk", ".ENV", "Server.PEM"))
            assertTrue(p, looksLikeSecretFile(p))
        for (p in listOf(".env.example", ".env.sample", ".env.template", ".env.dist", "src/env.ts", "id_rsa.pub", "keyboard.ts", "README.md", "src/key.ts", "environment.yml", "monkey.txt"))
            assertFalse(p, looksLikeSecretFile(p))
    }

    @Test fun `secret files are never sent, new, edited or committed`() {
        val r = repos.make()
        r.put("config/.env.production", "DB=one\n"); r.put("server.key", "KEYDATA\n"); r.put("a.txt", "changed\n"); r.commit("a mistake, but it happens")
        val committed = ok(r.work, Scope.COMMITTED)
        assertEquals(listOf("a.txt"), paths(committed.input))
        assertEquals(listOf("config/.env.production", "server.key"), committed.leftOut)
        lacks(requestJson(committed.input), "KEYDATA")

        r.put("config/.env.production", "DB=two\nPASSWORD=hunter2\n"); r.put(".env", "API_KEY=sk_live_123\n")
        r.put("deploy.pem", "-----BEGIN PRIVATE KEY-----\n"); r.put(".env.example", "API_KEY=\n")
        for (scope in listOf(Scope.ALL, Scope.UNCOMMITTED)) {
            val c = ok(r.work, scope)
            assertEquals(listOf(".env.example", "a.txt"), paths(c.input))
            assertEquals(listOf(".env", "config/.env.production", "deploy.pem", "server.key"), c.leftOut)
            for (s in listOf("hunter2", "sk_live_123", "PRIVATE KEY", "DB=two", "KEYDATA")) lacks(requestJson(c.input), s)
        }
    }

    @Test fun `only secret changes sends nothing and names them`() {
        val r = repos.make()
        r.put(".env", "TOKEN=abc\n")
        assertEquals("No changes to review. Files that look like they hold secrets are never sent: .env.", reason(r.work, Scope.UNCOMMITTED))
    }

    @Test fun `the secret filter holds whatever the user's diff settings are`() {
        val r = repos.make()
        r.put("app.pem", "OLDKEY\n"); r.commit("tracked key")
        r.put("app.pem", "NEWKEY_SECRET\n"); r.put("a.txt", "one\ntwo\nthree\n")
        for (key in listOf("diff.noprefix", "diff.mnemonicPrefix")) {
            r.git("config", key, "true")
            val c = ok(r.work, Scope.UNCOMMITTED)
            lacks(requestJson(c.input), "KEY")
            line(c.input.diff, "diff --git a/a.txt b/a.txt")
            assertEquals(listOf("app.pem"), c.leftOut)
            r.git("config", "--unset", key)
        }
    }
}
