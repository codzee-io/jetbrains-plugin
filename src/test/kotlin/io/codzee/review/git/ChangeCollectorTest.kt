package io.codzee.review.git

import io.codzee.review.api.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

class ChangeCollectorTest : ChangeCollectorCase() {
    @Test fun `all has the committed edit, unstaged edit and new file, not the ignored file`() {
        val r = repos.make()
        r.put("a.txt", "one\ntwo\nthree\n"); r.commit("edit a")
        r.put("keep.txt", "keep\nmore\n"); r.put("new.txt", "hello\n"); r.put("ignored.log", "noise\n")
        val i = input(r)
        assertEquals(Scope.ALL, i.scope)
        assertEquals(r.baseSha, i.baseSha)
        assertEquals(listOf("a.txt", "keep.txt", "new.txt"), paths(i))
        assertEquals("one\ntwo\nthree\n", content(i, "a.txt"))
        for (l in listOf("diff --git a/a.txt b/a.txt", "diff --git a/new.txt b/new.txt", "new file mode 100644", "--- /dev/null", "+++ b/new.txt", "@@ -0,0 +1 @@", "+hello")) line(i.diff, l)
        lacks(i.diff, "ignored.log")
    }

    @Test fun `committed leaves out unstaged edits and untracked files`() {
        val r = repos.make()
        r.put("a.txt", "one\ntwo\nthree\n"); r.commit("edit a")
        r.put("a.txt", "one\ntwo\nthree\nWORKING\n"); r.put("keep.txt", "dirty\n"); r.put("new.txt", "x\n")
        val i = input(r, Scope.COMMITTED)
        assertEquals(listOf("a.txt" to "one\ntwo\nthree\n"), files(i))
        lacks(i.diff, "WORKING")
    }

    @Test fun `uncommitted also sends the contents of files committed since the base`() {
        val r = repos.make()
        r.put("a.txt", "one\ntwo\nthree\n"); r.commit("edit a")
        r.put("keep.txt", "dirty\n"); r.put("new.txt", "x\n"); r.git("add", "keep.txt")
        val i = input(r, Scope.UNCOMMITTED)
        assertEquals(listOf("a.txt", "keep.txt", "new.txt"), paths(i))
        assertEquals("one\ntwo\nthree\n", content(i, "a.txt"))
        lacks(i.diff, "diff --git a/a.txt")
        line(i.diff, "diff --git a/keep.txt b/keep.txt")
        line(i.diff, "diff --git a/new.txt b/new.txt")
    }

    @Test fun `a deleted file is sent with null content in both scopes`() {
        val r = repos.make()
        r.work.resolve("keep.txt").deleteExisting()
        val i = input(r)
        assertEquals(listOf("keep.txt" to null), files(i))
        assertTrue(i.diff.contains("\ndeleted file mode "))
        r.commit("rm")
        assertEquals(listOf("keep.txt" to null), files(input(r, Scope.COMMITTED)))
    }

    @Test fun `a rename is a deletion and an addition`() {
        val r = repos.make()
        r.git("mv", "keep.txt", "moved.txt"); r.commit("mv")
        val i = input(r, Scope.COMMITTED)
        assertEquals(listOf("keep.txt" to null, "moved.txt" to "keep\n"), files(i))
        line(i.diff, "diff --git a/keep.txt b/keep.txt")
        line(i.diff, "diff --git a/moved.txt b/moved.txt")
    }

    @Test fun `spaces and non-English names keep forward slashes`() {
        val r = repos.make()
        r.put("dir one/sub/né file.txt", "x"); r.put("ગુજરાતી.txt", "y\n")
        val i = input(r)
        assertEquals(listOf("dir one/sub/né file.txt", "ગુજરાતી.txt"), paths(i))
        line(i.diff, "\\ No newline at end of file")
    }

    @Test fun `from a subfolder the paths stay relative to the root`() {
        val r = repos.make()
        r.put("pkg/inner/x.txt", "x\n")
        assertEquals(listOf("pkg/inner/x.txt"), paths(ok(r.work.resolve("pkg/inner")).input))
    }

    @Test fun `base is origin HEAD, then main, then master`() {
        for (branch in listOf("main", "master")) {
            val r = repos.make(branch)
            val base = r.baseSha
            r.git("remote", "set-head", "origin", "-d"); r.put("n.txt", "n\n")
            assertEquals(base, input(r).baseSha)
        }
        val trunk = repos.make("trunk")
        trunk.put("n.txt", "n\n")
        assertEquals(trunk.baseSha, input(trunk).baseSha)
        trunk.git("remote", "set-head", "origin", "-d")
        assertEquals("Couldn't find the remote's default branch. Run git fetch and try again.", reason(trunk.work))
    }

    @Test fun `base is the merge base, not the tip of the remote branch`() {
        val r = repos.make()
        val base = r.baseSha
        git(r.base, "clone", "-q", r.base.resolve("remote.git").toString(), "other")
        val other = TestRepo(r.base, r.base.resolve("other"))
        other.git("config", "user.name", "O"); other.git("config", "user.email", "o@example.com")
        other.put("theirs.txt", "t\n"); other.commit("theirs"); other.git("push", "-q", "origin", "main")
        r.git("fetch", "-q", "origin"); r.put("mine.txt", "m\n")
        assertEquals(base, input(r).baseSha)
        assertEquals(listOf("mine.txt"), paths(input(r)))
    }

    @Test fun `no remote, no repository, no git`() {
        val r = repos.make(remote = false)
        r.put("n.txt", "n\n")
        assertEquals("This folder has no git remote", reason(r.work))
        assertEquals("This folder has no git remote", collector.scopes(r.work)[Scope.ALL])
        assertEquals("This folder isn't inside a git repository.", reason(repos.folder()))
        val missing = ChangeCollector { _, _ -> throw GitMissing() }
        assertEquals("Git isn't installed or isn't on your PATH.", (missing.collect(Path.of("/x"), Scope.ALL) as Collected.Refused).reason)
        assertEquals("Git isn't installed or isn't on your PATH.", missing.scopes(Path.of("/x"))[Scope.ALL])
        val none = ChangeCollector(ProcessGitRunner(program = "no-such-git-program"))
        assertEquals("Git isn't installed or isn't on your PATH.", (none.collect(r.work, Scope.ALL) as Collected.Refused).reason)
    }

    @Test fun `each scope says whether it has something`() {
        val r = repos.make()
        val clean = mapOf(Scope.ALL to "No changes to review", Scope.COMMITTED to "No commits on this branch yet", Scope.UNCOMMITTED to "No uncommitted changes")
        assertEquals(clean, collector.scopes(r.work))
        for ((scope, text) in clean) assertEquals(text, reason(r.work, scope))
        r.put("n.txt", "n\n")
        assertEquals(mapOf(Scope.ALL to null, Scope.COMMITTED to "No commits on this branch yet", Scope.UNCOMMITTED to null), collector.scopes(r.work))
        r.commit("n")
        assertEquals(mapOf(Scope.ALL to null, Scope.COMMITTED to null, Scope.UNCOMMITTED to "No uncommitted changes"), collector.scopes(r.work))
    }

    @Test fun `CRLF files and a BOM are sent as they are`() {
        val r = repos.make()
        r.put("crlf.txt", "one\r\ntwo\r\n"); r.put("bom.txt", "\uFEFFone\n")
        val i = input(r)
        assertEquals("one\r\ntwo\r\n", content(i, "crlf.txt"))
        assertEquals("\uFEFFone\n", content(i, "bom.txt"))
        r.git("config", "core.autocrlf", "true"); r.put("a.txt", "one\r\ntwo\r\nthree\r\n")
        assertTrue(input(r).diff.contains("\n+three"))
    }

    @Test fun `a shallow clone with no merge base says so`() {
        val r = repos.make()
        r.put("f2.txt", "2"); r.commit("2"); r.git("push", "-q", "origin", "main")
        git(r.base, "clone", "-q", "--depth", "1", r.base.resolve("remote.git").toUri().toString(), "shallow")
        r.put("f3.txt", "3"); r.commit("3"); r.git("push", "-q", "origin", "main")
        val shallow = r.base.resolve("shallow")
        git(shallow, "fetch", "-q", "--depth", "1", "origin")
        shallow.resolve("n.txt").writeText("n\n")
        assertEquals("This is a shallow clone. Run git fetch --unshallow and try again.", reason(shallow))
    }

    @Test fun `root is found from a subfolder, and is null outside a repository`() {
        val r = repos.make()
        val deep = r.work.resolve("sub/deep").createDirectories()
        assertEquals(r.work.toRealPath(), collector.root(deep)!!.toRealPath())
        assertNull(collector.root(r.base))
    }
}
