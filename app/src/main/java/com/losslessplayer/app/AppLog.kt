package com.losslessplayer.app

import android.content.Context
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 全局日志(移植 iOS AppLog.swift):排查「播不了/卡 0%」用。
 * 内存环形缓冲(最近 2000 条)+ 追加写 filesDir/app.log,
 * 设置页「日志」可查看/复制/清空。
 * 红线:绝不记录 token/ARL/密码;URL 只记 scheme://host[:port]/path,
 * 不记查询串(Subsonic 的 t/s、Qobuz 签名、CDN 预签名都在查询串里)。
 * sanitize 再兜底抹掉长串凭证形状,埋点时手滑也不会落盘。
 * 任意线程可调 log();没 init 也能用(只有内存缓冲,不落盘)。
 */
object AppLog {

    private const val MAX_ENTRIES = 2000
    private const val MAX_FILE_BYTES = 2_000_000L
    private const val KEEP_FILE_BYTES = 1_000_000

    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    private val fileExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "applog").apply { isDaemon = true }
    }

    @Volatile private var logFile: File? = null
    @Volatile private var initialized = false

    // SimpleDateFormat 非线程安全,只在 lock 里用
    private val formatter = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 启动时调一次:定落盘文件、超 2MB 只留尾部约 1MB。重复调无副作用 */
    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
            logFile = File(context.applicationContext.filesDir, "app.log")
        }
        rotateIfNeeded()
        log("App", "日志启动")
    }

    fun log(tag: String, msg: String) = append(tag, msg)

    fun warn(tag: String, msg: String) = append(tag, "⚠️ $msg")

    fun error(tag: String, msg: String) = append(tag, "❌ $msg")

    /** 当前内存缓冲快照(旧到新),日志页直接渲染 */
    fun lines(): List<String> = synchronized(lock) { buffer.toList() }

    /** 全部日志拼成一段文本(复制用) */
    fun allText(): String = lines().joinToString("\n")

    /** 内存和 app.log 一起清掉 */
    fun clear() {
        synchronized(lock) { buffer.clear() }
        val file = logFile
        if (file != null) {
            fileExecutor.execute {
                runCatching { file.writeText("") }
            }
        }
        log("App", "日志已清空")
    }

    /**
     * URL 脱敏:只留 scheme://host[:port]/path,
     * 不带查询串、fragment 和账号密码。解析不了就截掉 ? 后面。
     */
    fun url(raw: String): String {
        val uri = runCatching { URI(raw) }.getOrNull()
        if (uri?.host != null) {
            val sb = StringBuilder()
            sb.append(uri.scheme ?: "?").append("://").append(uri.host)
            if (uri.port > 0) sb.append(':').append(uri.port)
            sb.append(uri.path ?: "")
            return sb.toString()
        }
        return raw.substringBefore('?').substringBefore('#')
    }

    private fun append(tag: String, message: String) {
        val line: String
        synchronized(lock) {
            line = "[${formatter.format(Date())}] [$tag] " + sanitize(message)
            buffer.addLast(line)
            while (buffer.size > MAX_ENTRIES) buffer.removeFirst()
        }
        val file = logFile ?: return
        fileExecutor.execute {
            runCatching { file.appendText(line + "\n") }
        }
    }

    /** app.log 超过 2MB 就只留尾部约 1MB(从整行开始),免得无限长 */
    private fun rotateIfNeeded() {
        val file = logFile ?: return
        fileExecutor.execute {
            runCatching {
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    val bytes = file.readBytes()
                    var tail = bytes.copyOfRange(
                        (bytes.size - KEEP_FILE_BYTES).coerceAtLeast(0), bytes.size
                    )
                    val newline = tail.indexOf('\n'.code.toByte())
                    if (newline >= 0) {
                        tail = tail.copyOfRange(newline + 1, tail.size)
                    }
                    file.writeBytes(tail)
                }
            }
        }
    }

    // MARK: - 脱敏兜底

    private val urlRegex = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'\)\]]+""")
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
    private val bearerRegex = Regex("""(?i)(bearer\s+)[A-Za-z0-9._-]+""")
    private val kvRegex = Regex(
        """(?i)\b(arl|sid|access_token|refresh_token|api_token|license_token|""" +
            """track_token|checkform|request_sig|user_auth_token|token|""" +
            """password|passwd|pwd)=[^&\s"';]+"""
    )
    private val jsonKvRegex = Regex(
        """(?i)("(?:arl|access_token|refresh_token|api_token|license_token|""" +
            """track_token|checkForm|user_auth_token|token|password)"\s*:\s*")[^"]*(")"""
    )
    private val longRunRegex = Regex("""[A-Za-z0-9_-]{80,}""")

    /** 抹掉凭证形状:URL 查询串、JWT、Bearer、key=value、JSON 凭证字段、超长串 */
    fun sanitize(message: String): String {
        var result = urlRegex.replace(message) { url(it.value) }
        result = jwtRegex.replace(result, "<token>")
        result = bearerRegex.replace(result, "$1<redacted>")
        result = kvRegex.replace(result, "$1=<redacted>")
        result = jsonKvRegex.replace(result, "$1<redacted>$2")
        result = longRunRegex.replace(result, "<redacted>")
        return result
    }
}
