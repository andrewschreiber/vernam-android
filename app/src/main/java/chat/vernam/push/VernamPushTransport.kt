package chat.vernam.push

import chat.vernam.ffi.PushEvent
import chat.vernam.ffi.PushHttpMethod
import chat.vernam.ffi.PushRequest
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends the core's [PushRequest]s with OkHttp: no redirects (a redirect could carry the linked
 * device's password to another host), no cookies, no cache. The core built every header and body;
 * this only executes them and hands back the status and body.
 */
object VernamPushTransport {

  private val TAG = Log.tag(VernamPushTransport::class.java)

  /** Answers are small JSON objects; anything larger is not one of ours. */
  private const val MAX_BODY_BYTES = 64 * 1024L

  private val client: OkHttpClient by lazy {
    AppDependencies.okHttpClient.newBuilder()
      .followRedirects(false)
      .followSslRedirects(false)
      .cookieJar(CookieJar.NO_COOKIES)
      .cache(null)
      .callTimeout(30, TimeUnit.SECONDS)
      .build()
  }

  fun send(request: PushRequest): PushEvent {
    val contentType = request.headers.firstOrNull { it.name.equals("Content-Type", ignoreCase = true) }?.value ?: "application/json"
    val body = request.body?.toRequestBody(contentType.toMediaType())
    val builder = Request.Builder().url(request.url)
    for (h in request.headers) {
      if (!h.name.equals("Content-Type", ignoreCase = true)) builder.header(h.name, h.value)
    }
    when (request.method) {
      PushHttpMethod.GET -> builder.get()
      PushHttpMethod.POST -> builder.post(body ?: ByteArray(0).toRequestBody(null))
      PushHttpMethod.DELETE -> if (body != null) builder.delete(body) else builder.delete()
    }
    return try {
      client.newCall(builder.build()).execute().use { response ->
        val bytes = response.body.source().let { source ->
          source.request(MAX_BODY_BYTES + 1)
          if (source.buffer.size > MAX_BODY_BYTES) {
            return PushEvent.HttpFailed("answer larger than $MAX_BODY_BYTES bytes")
          }
          source.buffer.readByteArray()
        }
        PushEvent.HttpResponse(response.code.toUShort(), bytes)
      }
    } catch (e: IOException) {
      // The URL may hold an endpoint id; log the method only.
      Log.w(TAG, "${request.method} failed: ${e.javaClass.simpleName}")
      PushEvent.HttpFailed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
    } catch (e: IllegalArgumentException) {
      PushEvent.HttpFailed("bad request: ${e.message}")
    }
  }
}
