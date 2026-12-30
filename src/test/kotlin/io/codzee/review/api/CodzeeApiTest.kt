package io.codzee.review.api

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

private const val BASE = "https://api.codzee.io"
private val TOKEN = "czed_" + "a".repeat(43)
private const val UNREACHABLE = "Could not reach Codzee. Check your connection and try again."

private class FakeSender(vararg answers: Any) : HttpSender {
    val requests = mutableListOf<ApiRequest>()
    private val left = answers.toMutableList()
    override fun send(request: ApiRequest): ApiAnswer {
        requests += request
        return when (val next = left.removeAt(0)) {
            is ApiAnswer -> next
            is IOException -> throw next
            else -> error("unexpected")
        }
    }
}

private fun api(sender: HttpSender, base: String = BASE) = CodzeeApi(base, "1.2.3", sender)
private fun <T> ApiResult<T>.value(): T = (this as ApiResult.Ok<T>).value
private fun ApiResult<*>.failed() = this as ApiResult.Failed

class CodzeeApiTest {
    @Test fun `apiBase takes https and local http, and falls back otherwise`() {
        assertEquals(BASE, apiBase(null))
        assertEquals(BASE, apiBase(""))
        assertEquals("https://api.example.test", apiBase("https://api.example.test/"))
        assertEquals("http://localhost:4000", apiBase("http://localhost:4000"))
        assertEquals("http://127.0.0.1:4000", apiBase("http://127.0.0.1:4000/"))
        for (bad in listOf("http://evil.test", "file:///etc/passwd", "https://api.example.test/path?x=1", "https://u:p@api.example.test", "nonsense", "https://a b"))
            assertEquals(bad, BASE, apiBase(bad))
    }

    @Test fun `each status shows its own text`() {
        assertEquals(UNREACHABLE, errorMessage(0, null))
        assertEquals("Not signed in to Codzee. Click Sign in.", errorMessage(401, "Sign in to Codzee in VS Code"))
        for (status in listOf(402, 403, 404, 409)) {
            assertEquals("The server's words", errorMessage(status, " The server's words "))
            assertEquals("Codzee answered with an error ($status). Try again, or update the plugin.", errorMessage(status, null))
        }
        assertEquals("These changes are too large to send for review. Review fewer files at a time.", errorMessage(413, "x"))
        assertEquals("No editor reviews left", errorMessage(429, "No editor reviews left"))
        assertEquals("Too many requests. Wait a minute and try again.", errorMessage(429, null))
        assertEquals("Codzee is not available right now. Try again in a few minutes.", errorMessage(503, "stack trace"))
    }

    @Test fun `a server message is cut at 500 characters and never names another editor`() {
        assertEquals(500, errorMessage(403, "x".repeat(2000)).length)
        for (name in listOf("VS Code", "VSCode", "Codex", "Claude Code", "Cursor"))
            assertEquals("Codzee answered with an error (409). Try again, or update the plugin.", errorMessage(409, "Open $name and retry"))
    }

    @Test fun `me sends the token and user agent and checks the shape`() {
        val good = """{"workspace":"Acme","login":"dev","limit":20,"used":6,"left":14,"resetsAt":"2027-01-01T00:00:00.000Z"}"""
        val s = FakeSender(ApiAnswer(200, good), ApiAnswer(200, """{"workspace":"Acme"}"""), ApiAnswer(200, "<html>"))
        val me = api(s).me(TOKEN).value()
        assertEquals(Account("Acme", "dev", 20, 6, 14, "2027-01-01T00:00:00.000Z"), me)
        val r = s.requests[0]
        assertEquals("GET", r.method)
        assertEquals("$BASE/api/editor/me", r.url)
        assertEquals("Bearer $TOKEN", r.headers["Authorization"])
        assertEquals("codzee-jetbrains-plugin/1.2.3", r.headers["User-Agent"])
        assertEquals("application/json", r.headers["Accept"])
        assertTrue(api(s).me(TOKEN) is ApiResult.Failed)
        assertTrue(api(s).me(TOKEN) is ApiResult.Failed)
    }

    @Test fun `no connection is a plain failure, never thrown, and holds no token`() {
        val f = api(FakeSender(IOException("secret $TOKEN"))).me(TOKEN).failed()
        assertEquals(0, f.status)
        assertEquals(UNREACHABLE, f.message)
        assertFalse(api(FakeSender()).toString().contains("czed_"))
        assertFalse(ApiRequest("GET", "u", mapOf("Authorization" to "Bearer $TOKEN"), "body").toString().contains("czed_"))
    }

    @Test fun `startReview posts the changes with null for a deleted file`() {
        val s = FakeSender(ApiAnswer(200, """{"id":"rev_1"}"""), ApiAnswer(200, """{"id":""}"""))
        val input = ReviewInput(listOf("https://github.com/a/b"), Scope.UNCOMMITTED, "a".repeat(40), "d", listOf(SentFile("a.kt", "x<y"), SentFile("b.kt", null)))
        assertEquals("rev_1", api(s).startReview(TOKEN, input).value())
        assertEquals("POST", s.requests[0].method)
        assertEquals("$BASE/api/editor/reviews", s.requests[0].url)
        assertEquals("application/json", s.requests[0].headers["Content-Type"])
        assertEquals(
            JsonParser.parseString("""{"remotes":["https://github.com/a/b"],"scope":"uncommitted","baseSha":"${"a".repeat(40)}","diff":"d","files":[{"path":"a.kt","content":"x<y"},{"path":"b.kt","content":null}]}"""),
            JsonParser.parseString(s.requests[0].body),
        )
        assertTrue(api(s).startReview(TOKEN, input) is ApiResult.Failed)
    }

    @Test fun `getReview keeps only well-formed findings`() {
        fun f(line: String = "3", severity: String = "major", file: String = "a.ts", start: String = "null") =
            """{"file":"$file","line":$line,"startLine":$start,"severity":"$severity","category":"bug","body":"b","suggestion":null}"""
        val list = listOf(f(), f(severity = "huge"), f(line = "\"3\""), f(line = "0"), f(line = "1.5"), f(file = ""), f(start = "\"1\""), "null", "7").joinToString(",")
        val s = FakeSender(ApiAnswer(200, """{"status":"done","summary":"s","message":null,"findings":[$list]}"""), ApiAnswer(200, """{"status":"odd"}"""))
        val r = api(s).getReview(TOKEN, "rev/1 x").value()
        assertEquals(ReviewResult(ReviewStatus.DONE, "s", null, listOf(Finding("a.ts", 3, null, Severity.MAJOR, "bug", "b", null))), r)
        assertEquals("$BASE/api/editor/reviews/rev%2F1%20x", s.requests[0].url)
        assertTrue(api(s).getReview(TOKEN, "x") is ApiResult.Failed)
    }

    @Test fun `revoke deletes the token`() {
        val s = FakeSender(ApiAnswer(200, """{"ok":true}"""))
        assertTrue(api(s).revoke(TOKEN) is ApiResult.Ok)
        assertEquals("DELETE", s.requests[0].method)
        assertEquals("$BASE/api/editor/token", s.requests[0].url)
    }

    private fun start(uri: String = "https://www.codzee.io/activate", complete: String = "$uri?code=WDJB-MJHT", base: String = BASE) = api(
        FakeSender(ApiAnswer(200, """{"deviceCode":"${"d".repeat(43)}","userCode":"WDJB-MJHT","verificationUri":"$uri","verificationUriComplete":"$complete","interval":5,"expiresIn":600}""")), base,
    ).deviceStart("IntelliJ IDEA on mac")

    @Test fun `deviceStart names the client and returns the code`() {
        val s = FakeSender(ApiAnswer(429, "{}"))
        api(s).deviceStart("x".repeat(150))
        val sent = JsonParser.parseString(s.requests[0].body).asJsonObject
        assertEquals("jetbrains", sent["client"].asString)
        assertEquals(100, sent["deviceName"].asString.length)
        assertNull(s.requests[0].headers["Authorization"])
        val d = start().value()
        assertEquals("WDJB-MJHT", d.userCode)
        assertEquals("https://www.codzee.io/activate?code=WDJB-MJHT", d.verificationUriComplete)
        assertFalse(d.toString().contains("ddd"))
    }

    @Test fun `deviceStart refuses pages that are not Codzee's`() {
        for (bad in listOf("http://www.codzee.io/activate", "https://evil.test/activate", "https://www.codzee.io.evil.test/a", "https://u@www.codzee.io/a", "https://www.codzee.io:8443/a", "http://localhost:3000/a", "javascript:alert(1)")) {
            assertTrue(bad, start(uri = bad) is ApiResult.Failed)
            assertTrue(bad, start(complete = bad) is ApiResult.Failed)
        }
        assertTrue(start(uri = "http://localhost:3000/activate", base = "http://localhost:4000") is ApiResult.Ok)
    }

    @Test fun `deviceToken reads every answer`() {
        fun poll(answer: Any) = api(FakeSender(answer)).deviceToken("dc")
        assertEquals(TOKEN, (poll(ApiAnswer(200, """{"token":"$TOKEN"}""")) as DevicePoll.Token).token)
        assertEquals(DevicePoll.Pending, poll(ApiAnswer(400, """{"error":"authorization_pending"}""")))
        assertEquals(DevicePoll.SlowDown, poll(ApiAnswer(400, """{"error":"slow_down"}""")))
        assertEquals(DevicePoll.Expired, poll(ApiAnswer(400, """{"error":"expired_token"}""")))
        assertEquals(DevicePoll.Denied, poll(ApiAnswer(400, """{"error":"access_denied"}""")))
        for (retry in listOf(IOException("x"), ApiAnswer(429, ""), ApiAnswer(502, ""))) assertEquals(DevicePoll.Retry, poll(retry))
        assertTrue(poll(ApiAnswer(200, """{"token":"nope"}""")) is DevicePoll.Failed)
        assertTrue(poll(ApiAnswer(400, """{"error":"odd"}""")) is DevicePoll.Failed)
        assertFalse(DevicePoll.Token(TOKEN).toString().contains("czed_"))
    }

    @Test fun `a redirect is never followed`() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/editor/me") { it.responseHeaders.add("Location", "/stolen"); it.sendResponseHeaders(302, -1); it.close() }
        server.createContext("/stolen") { hits.incrementAndGet(); it.sendResponseHeaders(200, -1); it.close() }
        server.start()
        try {
            val r = api(JdkSender(), "http://127.0.0.1:${server.address.port}").me(TOKEN).failed()
            assertEquals(302, r.status)
            assertEquals(0, hits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun `401 is still 401 when the IDE has a proxy login`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { it.sendResponseHeaders(401, -1); it.close() }
        server.start()
        try {
            val sender = JdkSender { authenticator(object : java.net.Authenticator() {}) }
            assertEquals(401, api(sender, "http://127.0.0.1:${server.address.port}").me(TOKEN).failed().status)
        } finally {
            server.stop(0)
        }
    }

    @Test fun `the allowance line gives the UTC reset date`() {
        assertEquals("14 of 20 editor reviews left this month, resets 1 January", allowanceLine(Account("w", "l", 20, 6, 14, "2027-01-01T00:00:00.000Z")))
        assertEquals("0 of 5 editor reviews left this month", allowanceLine(Account("w", "l", 5, 5, 0, "bad")))
    }
}
