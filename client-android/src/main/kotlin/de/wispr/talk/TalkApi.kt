package de.wispr.talk

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

// Never include credentials, provider responses or exception text in the UI or logs.
internal class TalkFailure(val hint: String) : Exception()
internal class Grant(val url: String, val token: String, val room: String)

internal fun validEndpoint(url: String, socket: Boolean = false): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawQuery != null ||
        uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)
    ) return false
    if (!socket && !uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return false
    val scheme = if (socket) "ws" else "http"
    return uri.scheme == scheme + "s" ||
        (BuildConfig.DEBUG && uri.scheme == scheme && uri.host == "127.0.0.1" && uri.port > 0)
}

internal fun validToken(token: String) = token.length in 1..8192 && token.all { it in '!'..'~' }

internal object TalkApi {
    val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val roomName = Regex("wispr-voice-[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")

    // Keep the device certificate on the configured origin. LiveKit uses the
    // separate client above and only receives its short-lived participant grant.
    private val service by lazy {
        check(validEndpoint(BuildConfig.PUBLIC_ORIGIN))
        val client = if (BuildConfig.PUBLIC_ORIGIN.startsWith("https://")) DeviceIdentity.client(http) else http
        client.newBuilder().callTimeout(130, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    }

    fun end(id: String) {
        val request = Request.Builder().url(BuildConfig.PUBLIC_ORIGIN + "/v1/app/room")
            .header("X-Request-ID", id).delete().build()
        service.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    suspend fun ready(): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(BuildConfig.PUBLIC_ORIGIN + "/v1/app/ready").build()
        val call = service.newCall(request)
        call.timeout().timeout(8, TimeUnit.SECONDS)
        call.execute().use { it.code == 204 }
    }

    suspend fun open(id: String): Grant {
        val data = post("room", ByteArray(0).toRequestBody(), id)
        return try {
            val url = data.get("url") as String
            val token = data.get("token") as String
            val room = data.get("room") as String
            check(validEndpoint(url, socket = true) && validToken(token) && roomName.matches(room))
            Grant(url, token, room)
        } catch (_: Exception) {
            throw TalkFailure("Couldn’t join the conversation. Try again.")
        }
    }

    suspend fun transcribe(wav: ByteArray): String {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("audio", "voice.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
        return post("dictate", body).opt("text") as? String
            ?: throw TalkFailure(NO_TRANSCRIPT)
    }

    private suspend fun post(action: String, body: RequestBody, id: String? = null): JSONObject = withContext(Dispatchers.IO) {
        if (!validEndpoint(BuildConfig.PUBLIC_ORIGIN)) throw TalkFailure("This build has no voice service.")
        val request = Request.Builder().url(BuildConfig.PUBLIC_ORIGIN + "/v1/app/" + action)
            .apply { if (id != null) header("X-Request-ID", id) }.post(body).build()
        val call = service.newCall(request)
        if (action == "room") call.timeout().timeout(15, TimeUnit.SECONDS)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val message = if (e is SSLException) "Couldn’t verify this device or the service."
                        else "Can’t reach wispr. Check your connection and try again."
                    continuation.resumeWithException(TalkFailure(message))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        continuation.resume(response.use { readResult(it, action) })
                    } catch (e: Exception) {
                        continuation.resumeWithException(e as? TalkFailure
                            ?: TalkFailure("Couldn’t read the response. Try again."))
                    }
                }
            })
        }
    }

    internal fun readResult(response: Response, action: String): JSONObject {
        if (action == "dictate" && response.code == 504) throw TalkFailure(NO_TRANSCRIPT)
        if (action == "room" && response.code == 503) throw TalkFailure("Voice is unavailable. Try again later.")
        when (response.code) {
            200 -> Unit
            401, 403 -> throw TalkFailure("This device hasn’t been approved for wispr.")
            409, 429 -> throw TalkFailure("wispr is busy. Try again in a moment.")
            413 -> throw TalkFailure("Recording too long. Try a shorter clip.")
            else -> throw TalkFailure("This service is unavailable. Try again later.")
        }
        val source = checkNotNull(response.body).source()
        check(!source.request(256 * 1024L))
        val json = source.readUtf8()
        if (action == "dictate" && json.isBlank()) throw TalkFailure(NO_TRANSCRIPT)
        return JSONObject(json)
    }
}
