package io.codzee.review

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** A pretend Codzee on this computer. It keeps nothing and prints only the method and path of each request. */
class FakeCodzee(port: Int = 0) {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    val url: String get() = "http://localhost:${server.address.port}"
    @Volatile private var answer = "authorization_pending"
    private val token = "czed_" + "f".repeat(43)

    init {
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            println("${exchange.requestMethod} ${exchange.requestURI.path}")
            exchange.use(::handle)
        }
        server.start()
    }

    fun stop() = server.stop(0)

    private fun handle(e: HttpExchange) {
        val signedIn = e.requestHeaders.getFirst("Authorization") == "Bearer $token"
        when ("${e.requestMethod} ${e.requestURI.path}") {
            "POST /api/editor/device/start" -> {
                answer = "authorization_pending"
                e.json(200, """{"deviceCode":"${"d".repeat(43)}","userCode":"WDJB-MJHT","verificationUri":"$url/activate","verificationUriComplete":"$url/activate?code=WDJB-MJHT","interval":2,"expiresIn":600}""")
            }
            "POST /api/editor/device/token" -> if (answer == "ok") e.json(200, """{"token":"$token"}""") else e.json(400, """{"error":"$answer"}""")
            "GET /activate" -> e.page("""<h1>Pretend Codzee</h1><p>Your code: <b>WDJB-MJHT</b></p><form method="post" action="/connect"><button>Connect</button></form><form method="post" action="/cancel"><button>Cancel</button></form>""")
            "POST /connect" -> { answer = "ok"; e.page("<h1>Connected</h1><p>Go back to the IDE.</p>") }
            "POST /cancel" -> { answer = "access_denied"; e.page("<h1>Cancelled</h1>") }
            "GET /api/editor/me" -> if (signedIn) e.json(200, """{"workspace":"Acme workspace","login":"johndoe","limit":20,"used":6,"left":14,"resetsAt":"2027-01-01T00:00:00.000Z"}""") else e.json(401, "{}")
            "DELETE /api/editor/token" -> e.json(200, """{"ok":true}""")
            else -> e.json(404, """{"message":"Not in the pretend Codzee"}""")
        }
    }

    private fun HttpExchange.json(status: Int, body: String) = send(status, "application/json", body)
    private fun HttpExchange.page(body: String) = send(200, "text/html; charset=utf-8", "<!doctype html><title>Pretend Codzee</title>$body")
    private fun HttpExchange.send(status: Int, type: String, body: String) {
        requestBody.readAllBytes()
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", type)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }
}

fun main() {
    println("Pretend Codzee is running at ${FakeCodzee(4000).url}. Press Ctrl+C to stop.")
    Thread.currentThread().join()
}
