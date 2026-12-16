package de.wispr.talk

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

// Never include credentials, provider responses or exception text in the UI or logs.
internal class TalkFailure(val hint: String) : Exception()
internal class Settings(val origin: String, val bearer: String)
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

    private val roomName = Regex("wispr-talk-[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")

    suspend fun open(settings: Settings): Grant = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(settings.origin.trimEnd('/') + "/v1/talk/room")
            .header("Authorization", "Bearer " + settings.bearer)
            .post(ByteArray(0).toRequestBody())
            .build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(TalkFailure("Check your connection and server address, then retry."))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    continuation.resume(response.use(::readGrant))
                } catch (e: TalkFailure) {
                    continuation.resumeWithException(e)
                } catch (_: Exception) {
                    continuation.resumeWithException(TalkFailure("Invalid room details. Check the Talk server."))
                }
            }
        })
    }

    private fun readGrant(response: Response): Grant {
        when (response.code) {
            200 -> Unit
            401, 403 -> throw TalkFailure("Open settings and check your Talk token.")
            409 -> throw TalkFailure("Another session is open. End it or wait a moment, then retry.")
            503 -> throw TalkFailure("The voice service is unavailable. Try again shortly.")
            in 300..399 -> throw TalkFailure("Use the final server address. Redirects are blocked.")
            else -> throw TalkFailure("Server error (${response.code}). Check the address and retry.")
        }
        val source = checkNotNull(response.body).source()
        check(!source.request(64 * 1024L))
        val data = JSONObject(source.readUtf8())
        val url = data.get("url") as String
        val token = data.get("token") as String
        val room = data.get("room") as String
        check(validEndpoint(url, socket = true) && validToken(token) && roomName.matches(room))
        return Grant(url, token, room)
    }
}
