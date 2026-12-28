package com.noteheim.app

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The server refused. Anything else that goes wrong (IOException) means it couldn't be reached. */
class ApiException(val status: Int, message: String, val extra: Refusal = Refusal()) : Exception(message) {
    /** The cloud says when it goes on after too much of something. */
    val rest get() = if (status == 429 && extra.until > 0) maxOf(1000, extra.until - System.currentTimeMillis()) else null
}

private const val DAY = 24 * 3600_000L

fun refusal(status: Int, text: String, cloud: Boolean, now: Long = System.currentTimeMillis()): ApiException {
    val body = runCatching { json.decodeFromString<Refusal>(text) }.getOrNull()
        // Cloudflare's own page: the service has used up its day, which ends at midnight in UTC.
        ?: if (cloud && status == 429 && "1027" in text) Refusal(kind = "service", until = (now / DAY + 1) * DAY) else Refusal()
    // A proxy in front of a stopped server answers with its own error page. That is "unreachable", not a refusal.
    return ApiException(status, body.error ?: "The server answered with error $status", body)
}

@Serializable
data class Session(
    val url: String = "",
    val token: String = "",
    val key: String = "",
    val me: Me? = null,
    /** It is the hosted service, which has plans. */
    val cloud: Boolean = false,
    /** When the server last got the address for pushes, see [Push]. 0 if it can't send any. */
    val push: Long = 0,
    /** What the server last said in [Batch.push]. */
    val browsers: Boolean = false,
) {
    val notes by lazy { Notes(key) }
}

class Api(private val prefs: SharedPreferences) {
    var session: Session = prefs.getString("session", null)?.let { json.decodeFromString<Session>(it) } ?: Session()
        set(value) {
            field = value
            prefs.edit().putString("session", json.encodeToString(value)).apply()
        }

    /** The token while signing in. Not stored, so that an interrupted sign-in leaves nothing behind. */
    @Volatile var trial = ""

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            // The token goes to our own server and nowhere else.
            val s = session
            val token = trial.ifEmpty { s.token }
            val ours = token.isNotEmpty() && chain.request().url.toString().startsWith("${s.url}/")
            val response = chain.proceed(if (ours) chain.request().newBuilder().header("Authorization", "Bearer $token").build() else chain.request())
            // Here, because pictures and players don't say why they get nothing.
            if (ours && s.cloud) {
                val path = response.request.url.encodedPath
                if (response.code == 410 && path.startsWith("/files/")) Repo.markRemoved(listOf(path.substringAfterLast('/')))
                if (response.code == 429) refusal(429, response.peekBody(10_000).string(), true).extra.run { if (kind != null) Repo.warn(Limit(kind, 0, until)) }
            }
            response
        }
        .addInterceptor(decrypt)
        .build()

    /** The phone asks whether the connection is still alive. In the cloud these pings don't wake anything up, and don't count. */
    val sockets: OkHttpClient = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).pingInterval(30, TimeUnit.SECONDS).build()

    fun url(path: String) = session.url + path
    fun thumb(f: FileInfo) = url("/thumbs/${f.id}#${f.key}")
    fun file(f: FileInfo) = url("/files/${f.id}#${f.key},${f.size}")

    suspend inline fun <reified T> call(method: String, path: String, body: JsonObject? = null): T = call(method, path, body, serializer<T>())

    /** Off the main thread, because a page of notes is long. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> call(method: String, path: String, body: JsonObject?, type: KSerializer<T>): T = withContext(Dispatchers.Default) {
        val text = send(method, path, body?.run { "$this".toRequestBody(JSON) })
        try {
            if (type == Unit.serializer()) Unit as T else json.decodeFromString(type, text)
        } catch (e: SerializationException) { // the sign-in page of some Wi-Fi
            throw IOException(e)
        }
    }

    suspend fun send(method: String, path: String, body: RequestBody?): String {
        val b = body ?: if (method == "POST" || method == "PUT" || method == "PATCH") ByteArray(0).toRequestBody() else null
        return http.newCall(Request.Builder().url(url(path)).method(method, b).build()).run { it.checked().body.string() }
    }
}

val JSON = "application/json".toMediaType()

/** Without what is null. */
fun obj(vararg fields: Pair<String, Any?>) = JsonObject(buildMap { for ((k, v) in fields) if (v != null) put(k, element(v)) })

private fun element(v: Any?): JsonElement = when (v) {
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map(::element))
    else -> JsonPrimitive("$v")
}

fun Response.checked(): Response {
    if (isSuccessful) return this
    throw refusal(code, body.string(), Repo.api.session.cloud)
}

/** Executes the call off the main thread, and hangs up when the coroutine is cancelled. */
suspend fun <T> Call.run(read: (Response) -> T): T = coroutineScope {
    val hangUp = launch(Dispatchers.Unconfined) {
        try {
            awaitCancellation()
        } finally {
            cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { execute().use(read) }
    } finally {
        hangUp.cancel()
    }
}

private val scheme = Regex("^https?://.*", RegexOption.IGNORE_CASE)
private val local = Regex("""^(\[.*]|\d+(\.\d+){3}|[^.:/]+|.*\.(local|lan|home|internal|localhost|home\.arpa))(:\d+)?$""", RegexOption.IGNORE_CASE)

/** Someone who types a bare address means https, except where a certificate is unlikely: on their own network. */
fun withScheme(address: String): String {
    val a = address.trim().trimEnd('/')
    return if (scheme.matches(a)) a else if (local.matches(a)) "http://$a" else "https://$a"
}
