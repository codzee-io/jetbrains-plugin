package io.codzee.review.api

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Not a data class: the headers hold the token and the body holds code. */
class ApiRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

class ApiAnswer(val status: Int, val body: String)

/** Sends one request and waits for the answer. Must never follow a redirect. */
fun interface HttpSender {
    @Throws(IOException::class)
    fun send(request: ApiRequest): ApiAnswer
}

class JdkSender(configure: HttpClient.Builder.() -> Unit = {}) : HttpSender {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(LIMIT_SECONDS))
        .apply(configure)
        // Last, so nothing can turn it on: a redirect could carry the token to another address.
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun send(request: ApiRequest): ApiAnswer {
        val body = request.body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val http = HttpRequest.newBuilder(URI(request.url)).method(request.method, body)
        request.headers.forEach { (name, value) -> http.header(name, value) }
        val answer = client.sendAsync(http.build(), HttpResponse.BodyHandlers.ofString())
        try {
            // The limit covers the whole answer, not only its headers.
            return answer.get(LIMIT_SECONDS, TimeUnit.SECONDS).let { ApiAnswer(it.statusCode(), it.body()) }
        } catch (e: ExecutionException) {
            // With a proxy login set, some Java versions refuse a 401 that has no WWW-Authenticate header.
            if (e.cause?.message.orEmpty().contains("header missing for response code 401")) return ApiAnswer(401, "")
            throw IOException("Request failed", e.cause)
        } catch (e: TimeoutException) {
            throw IOException("Request timed out", e)
        } finally {
            answer.cancel(true)
        }
    }

    private companion object {
        const val LIMIT_SECONDS = 60L
    }
}
