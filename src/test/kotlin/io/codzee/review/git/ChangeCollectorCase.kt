package io.codzee.review.git

import io.codzee.review.api.ReviewInput
import io.codzee.review.api.Scope
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.nio.file.Path

abstract class ChangeCollectorCase {
    protected val repos = TestRepos()
    protected val collector = ChangeCollector(ProcessGitRunner())

    @After fun clean() = repos.delete()

    protected fun collect(cwd: Path, scope: Scope = Scope.ALL) = collector.collect(cwd, scope)
    protected fun ok(cwd: Path, scope: Scope = Scope.ALL): Collected.Changes = when (val r = collect(cwd, scope)) {
        is Collected.Changes -> r
        is Collected.Refused -> throw AssertionError(r.reason)
    }
    protected fun input(r: TestRepo, scope: Scope = Scope.ALL) = ok(r.work, scope).input
    protected fun reason(cwd: Path, scope: Scope = Scope.ALL) = (collect(cwd, scope) as Collected.Refused).reason
    protected fun paths(i: ReviewInput) = i.files.map { it.path }.sorted()
    protected fun content(i: ReviewInput, path: String) = i.files.single { it.path == path }.content
    protected fun files(i: ReviewInput) = i.files.map { it.path to it.content }.sortedBy { it.first }
    protected fun line(text: String, line: String) = assertTrue("no line: $line\n$text", line in text.split("\n"))
    protected fun lacks(text: String, part: String) = assertFalse("has $part", text.contains(part))
}
