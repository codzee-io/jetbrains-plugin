package io.codzee.review

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** A pretend Codzee on this computer. It keeps nothing and prints only the method and path of each request. */
class FakeCodzee(port: Int = 0, private val reviewTakesMs: Long = 0) {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    val url: String get() = "http://localhost:${server.address.port}"
    @Volatile private var answer = "authorization_pending"
    @Volatile var used = 6
        private set
    private val reviews = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
    val token = "czed_" + "f".repeat(43)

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
            "GET /api/editor/me" -> if (signedIn) e.json(200, """{"workspace":"Acme workspace","login":"johndoe","limit":20,"used":$used,"left":${20 - used},"resetsAt":"2027-01-01T00:00:00.000Z"}""") else e.json(401, "{}")
            "DELETE /api/editor/token" -> e.json(200, """{"ok":true}""")
            "POST /api/editor/reviews" -> if (!signedIn) e.json(401, "{}") else {
                val id = "rev_${reviews.size + 1}"
                reviews[id] = System.currentTimeMillis() + reviewTakesMs to findings(e.requestBody.readAllBytes().decodeToString())
                used++
                e.json(200, """{"id":"$id"}""")
            }
            else -> if (e.requestURI.path.startsWith("/api/editor/reviews/")) {
                val review = reviews[e.requestURI.path.substringAfterLast('/')]
                when {
                    !signedIn -> e.json(401, "{}")
                    review == null -> e.json(404, """{"message":"Review not found"}""")
                    System.currentTimeMillis() < review.first -> e.json(200, """{"status":"running","summary":null,"message":null,"findings":[]}""")
                    else -> e.json(200, """{"status":"done","summary":"Pretend review","message":null,"findings":${review.second}}""")
                }
            } else e.json(404, """{"message":"Not in the pretend Codzee"}""")
        }
    }

    /** Made-up findings on the lines that were sent: up to one critical, one major and one minor for each file. */
    private fun findings(request: String): String {
        val out = JsonArray()
        for (file in JsonParser.parseString(request).asJsonObject["files"].asJsonArray.map { it.asJsonObject }) {
            val content = file["content"].takeIf { it.isJsonPrimitive }?.asString ?: continue
            val lines = content.lines().withIndex().filter { it.value.isNotBlank() }
            val bodies = listOf(
                "critical" to "**Order total ignores the discount.** `total` adds up the prices but never takes the discount off.\n\n**Impact if merged:** customers are charged too much.",
                "major" to "**File handle is never closed.** The file stays open when reading fails.",
                "minor" to "**Unused parameter.** Nothing reads it.\n\n**Why minor:** it changes nothing for users.",
            )
            for ((n, line) in lines.takeLast(3).withIndex()) out.add(JsonObject().apply {
                add("file", file["path"])
                addProperty("line", line.index + 1)
                add("startLine", JsonNull.INSTANCE)
                addProperty("severity", bodies[n].first)
                addProperty("category", "bug")
                addProperty("body", bodies[n].second)
                if (n == 2) add("suggestion", JsonNull.INSTANCE) else addProperty("suggestion", line.value + "  # fixed by Codzee")
            })
        }
        return out.toString()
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
    println("Pretend Codzee is running at ${FakeCodzee(4000, reviewTakesMs = 8_000).url}. Press Ctrl+C to stop.")
    Thread.currentThread().join()
}
