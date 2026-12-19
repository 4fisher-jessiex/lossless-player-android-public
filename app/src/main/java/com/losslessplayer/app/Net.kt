package com.losslessplayer.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 全 App 共用的 OkHttp 封装。各音源/补全/下载都走这一个 client(连接池复用)。
 * getJson/getText 失败一律返回 null 不抛,调用方静默隐藏/换源。
 */
object Net {

    const val BROWSER_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** URL 查询参数编码(空格转 %20,不用 +) */
    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** GET 文本;非 200/网络错误返回 null。没给 UA 时补浏览器 UA */
    suspend fun getText(url: String, headers: Map<String, String> = emptyMap()): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(url)
                if (headers.keys.none { it.equals("User-Agent", true) }) {
                    builder.header("User-Agent", BROWSER_UA)
                }
                for ((k, v) in headers) builder.header(k, v)
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }.getOrNull()
        }

    /** GET JSON 对象;失败/不是 JSON 对象返回 null */
    suspend fun getJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? {
        val text = getText(url, headers) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /** POST 表单(application/x-www-form-urlencoded),返回 JSON 对象,失败 null */
    suspend fun postFormJson(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject? {
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return postJson(url, body, "application/x-www-form-urlencoded", headers)
    }

    /** POST 原始 body(默认 JSON),返回 JSON 对象,失败 null */
    suspend fun postJson(
        url: String,
        body: String,
        contentType: String = "application/json",
        headers: Map<String, String> = emptyMap(),
    ): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val builder = Request.Builder().url(url)
                .post(body.toRequestBody(contentType.toMediaType()))
            if (headers.keys.none { it.equals("User-Agent", true) }) {
                builder.header("User-Agent", BROWSER_UA)
            }
            for ((k, v) in headers) builder.header(k, v)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else resp.body?.string()?.let { runCatching { JSONObject(it) }.getOrNull() }
            }
        }.getOrNull()
    }
    /** 原始响应:状态码 + 响应体文本。Tidal/Deezer 要按状态码和错误体分步排错时用 */
    data class RawResponse(val status: Int, val body: String) {
        val json: JSONObject? get() = runCatching { JSONObject(body) }.getOrNull()
    }

    /** GET 原始响应;网络错误返回 null,HTTP 非 200 也照常返回(调用方看 status) */
    suspend fun getRaw(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): RawResponse? = requestRaw(url, null, null, headers)

    /** POST 原始 body,返回原始响应;网络错误返回 null */
    suspend fun postRaw(
        url: String,
        body: String,
        contentType: String = "application/json",
        headers: Map<String, String> = emptyMap(),
    ): RawResponse? = requestRaw(url, body, contentType, headers)

    /** POST 表单,返回原始响应;网络错误返回 null */
    suspend fun postFormRaw(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): RawResponse? {
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return postRaw(url, body, "application/x-www-form-urlencoded", headers)
    }

    private suspend fun requestRaw(
        url: String,
        body: String?,
        contentType: String?,
        headers: Map<String, String>,
    ): RawResponse? = withContext(Dispatchers.IO) {
        runCatching {
            val builder = Request.Builder().url(url)
            if (body != null) {
                builder.post(
                    body.toRequestBody(
                        (contentType ?: "application/json").toMediaType()
                    )
                )
            }
            if (headers.keys.none { it.equals("User-Agent", true) }) {
                builder.header("User-Agent", BROWSER_UA)
            }
            for ((k, v) in headers) builder.header(k, v)
            client.newCall(builder.build()).execute().use { resp ->
                RawResponse(resp.code, resp.body?.string() ?: "")
            }
        }.getOrNull()
    }
}
