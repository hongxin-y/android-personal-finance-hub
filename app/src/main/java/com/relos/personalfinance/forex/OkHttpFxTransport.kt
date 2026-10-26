package com.relos.personalfinance.forex

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 默认 HTTPS 传输：系统默认 TLS 校验（不信任所有证书），20 秒超时，响应最大 2 MiB，
 * 非 2xx 直接抛出且不重试；协程取消时取消底层 HTTP 调用。
 */
class OkHttpFxTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
    private val maxResponseBytes: Int = 2 * 1024 * 1024,
) : FxTransport {

    override suspend fun get(url: String): String = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Accept", "text/csv").build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            override fun onResponse(call: Call, response: Response) {
                try { response.use {
                if (!response.isSuccessful) throw FxHttpException(response.code, "HTTP ${response.code}")
                val body = response.body ?: throw FxResponseException("响应体为空")
                if (body.contentLength() > maxResponseBytes) {
                    throw FxResponseException("响应超过 ${maxResponseBytes} 字节上限")
                }
                val text = body.byteStream().use { stream ->
                    readBounded(stream, maxResponseBytes).toString(Charsets.UTF_8)
                }
                if (continuation.isActive) continuation.resume(text)
                } } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw FxResponseException("响应超过 $limit 字节上限")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
