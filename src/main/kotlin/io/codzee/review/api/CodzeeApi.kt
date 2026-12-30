package io.codzee.review.api

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

const val DEFAULT_API_URL = "https://api.codzee.io"
const val WEB_URL = "https://www.codzee.io"

private val TOKEN_SHAPE = Regex("^czed_[A-Za-z0-9_-]{40,60}$")
private val USER_CODE_SHAPE = Regex("^[A-Za-z0-9-]{4,24}$")
private const val MAX_DEVICE_NAME = 100

private fun URI.isLocal() = host == "localhost" || host == "127.0.0.1"

/**
 * The API address: https, or http only to this machine for development. Anything else, or anything with
 * a path or query, gives the default, so the token can't be sent elsewhere by accident.
 */
fun apiBase(setting: String?): String {
    val uri = runCatching { URI(setting.orEmpty().trim()) }.getOrNull() ?: return DEFAULT_API_URL
    val ok = uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null &&
        uri.path.orEmpty() in setOf("", "/") &&
        (uri.scheme == "https" || (uri.scheme == "http" && uri.isLocal()))
    return if (ok) "${uri.scheme}://${uri.authority}" else DEFAULT_API_URL
}

/** The Codzee editor API. Calls block, never throw for a failed request, and never log. */
class CodzeeApi(private val base: String, private val version: String, private val sender: HttpSender) {

    fun me(token: String): ApiResult<Account> = call("GET", "/api/editor/me", token) { d ->
        Account(
            d.string("workspace") ?: return@call null,
            d.string("login") ?: return@call null,
            d.int("limit") ?: return@call null,
            d.int("used") ?: return@call null,
            d.int("left") ?: return@call null,
            d.string("resetsAt") ?: return@call null,
        )
    }

    /** Ends the token on Codzee's side. */
    fun revoke(token: String): ApiResult<Unit> = call("DELETE", "/api/editor/token", token) { d ->
        if ((d["ok"] as? JsonPrimitive)?.let { it.isBoolean && it.asBoolean } == true) Unit else null
    }

    /** Uses one review. Never call this again for the same click: a lost answer may still have started it. */
    fun startReview(token: String, input: ReviewInput): ApiResult<String> =
        call("POST", "/api/editor/reviews", token, requestJson(input)) { d -> d.string("id")?.takeIf { it.isNotEmpty() } }

    fun getReview(token: String, id: String): ApiResult<ReviewResult> {
        val segment = URLEncoder.encode(id, Charsets.UTF_8).replace("+", "%20")
        return call("GET", "/api/editor/reviews/$segment", token) { d ->
            val status = ReviewStatus.entries.firstOrNull { it.name.lowercase() == d.string("status") } ?: return@call null
            val findings = (d["findings"] as? JsonArray)?.mapNotNull(::finding).orEmpty()
            ReviewResult(status, d.string("summary"), d.string("message")?.take(500), findings)
        }
    }

    fun deviceStart(deviceName: String): ApiResult<DeviceStart> {
        val body = JsonObject().apply {
            addProperty("deviceName", deviceName.take(MAX_DEVICE_NAME))
            addProperty("client", "jetbrains")
        }
        return call("POST", "/api/editor/device/start", null, body.toString()) { d ->
            val deviceCode = d.string("deviceCode")?.takeIf { it.length in 20..512 } ?: return@call null
            val userCode = d.string("userCode")?.takeIf(USER_CODE_SHAPE::matches) ?: return@call null
            val page = d.string("verificationUri")?.takeIf(::isCodzeePage) ?: return@call null
            val complete = d.string("verificationUriComplete")
            if (complete != null && !isCodzeePage(complete)) return@call null
            DeviceStart(deviceCode, userCode, page, complete, (d.int("interval") ?: 5).coerceIn(1, 60), (d.int("expiresIn") ?: 600).coerceIn(1, 1800))
        }
    }

    fun deviceToken(deviceCode: String): DevicePoll {
        val body = JsonObject().apply { addProperty("deviceCode", deviceCode) }
        val answer = send("POST", "/api/editor/device/token", null, body.toString()) ?: return DevicePoll.Retry
        val data = parse(answer.body)
        if (answer.status in 200..299) {
            val token = data?.string("token")?.takeIf(TOKEN_SHAPE::matches) ?: return DevicePoll.Failed(BAD_ANSWER)
            return DevicePoll.Token(token)
        }
        if (answer.status == 429 || answer.status >= 500) return DevicePoll.Retry
        return when (data?.string("error")) {
            "authorization_pending" -> DevicePoll.Pending
            "slow_down" -> DevicePoll.SlowDown
            "expired_token" -> DevicePoll.Expired
            "access_denied" -> DevicePoll.Denied
            else -> DevicePoll.Failed(errorMessage(answer.status, data?.string("message")))
        }
    }

    /** Only Codzee's own pages may be opened; pages on this machine only while the API is on this machine too. */
    private fun isCodzeePage(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (uri.host == null || uri.userInfo != null) return false
        val api = URI(base)
        if (uri.isLocal()) return api.isLocal() && uri.scheme in setOf("http", "https")
        return uri.scheme == "https" && uri.authority in setOf(URI(WEB_URL).authority, api.authority)
    }

    private fun send(method: String, path: String, token: String?, body: String?): ApiAnswer? {
        val headers = buildMap {
            put("Accept", "application/json")
            put("User-Agent", "codzee-jetbrains-plugin/$version")
            if (body != null) put("Content-Type", "application/json")
            if (token != null) put("Authorization", "Bearer $token")
        }
        return try {
            sender.send(ApiRequest(method, base + path, headers, body))
        } catch (_: IOException) {
            null
        }
    }

    private fun <T : Any> call(method: String, path: String, token: String?, body: String? = null, read: (JsonObject) -> T?): ApiResult<T> {
        val answer = send(method, path, token, body) ?: return ApiResult.Failed(0, UNREACHABLE)
        val data = parse(answer.body)
        if (answer.status !in 200..299) return ApiResult.Failed(answer.status, errorMessage(answer.status, data?.string("message")))
        val value = data?.let(read) ?: return ApiResult.Failed(answer.status, BAD_ANSWER)
        return ApiResult.Ok(value)
    }
}

/** The request body. The same changes always give the same text, so its hash can recognise them. */
fun requestJson(input: ReviewInput): String = JsonObject().apply {
    add("remotes", JsonArray().apply { input.remotes.forEach(::add) })
    addProperty("scope", input.scope.wire)
    addProperty("baseSha", input.baseSha)
    addProperty("diff", input.diff)
    add("files", JsonArray().apply {
        for (f in input.files) add(JsonObject().apply {
            addProperty("path", f.path)
            add("content", f.content?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)
        })
    })
}.toString()

private fun parse(text: String): JsonObject? = try {
    JsonParser.parseString(text) as? JsonObject
} catch (_: JsonParseException) {
    null
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.asString

private fun JsonObject.int(key: String): Int? {
    val number = (this[key] as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble ?: return null
    return if (number % 1.0 == 0.0 && number in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) number.toInt() else null
}

private fun JsonObject.isNull(key: String) = this[key] is JsonNull

private fun finding(e: JsonElement): Finding? {
    val o = e as? JsonObject ?: return null
    val startLine = o.int("startLine")
    val suggestion = o.string("suggestion")
    if (startLine == null && !o.isNull("startLine") || startLine != null && startLine < 1) return null
    if (suggestion == null && !o.isNull("suggestion")) return null
    return Finding(
        file = o.string("file")?.takeIf { it.isNotEmpty() } ?: return null,
        line = o.int("line")?.takeIf { it >= 1 } ?: return null,
        startLine = startLine,
        severity = Severity.of(o.string("severity")) ?: return null,
        category = o.string("category") ?: return null,
        body = o.string("body") ?: return null,
        suggestion = suggestion,
    )
}
