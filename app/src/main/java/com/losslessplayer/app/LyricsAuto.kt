package com.losslessplayer.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** 歌词补全结果:文本 + 来源标注 + 是否同步歌词 */
data class LyricsResult(val text: String, val source: String, val synced: Boolean)

/**
 * 歌词自动补全(移植 iOS Lyrics.swift 的 LyricsResolver):
 * 本地同名 .lrc → 缓存 → 原音源自带(私人服务器/Qobuz;Tidal/Deezer
 * 契约里没有 lyrics 方法,跳过) → LRCLIB → 网易云 → QQ。
 * 同步歌词优先:某来源只有纯文本时先留作兜底,继续找同步版,
 * 全部找完都没有同步版才用纯文本。成功落缓存文件(带来源标注),
 * 全失败记负缓存 3 天,期间不再联网重试(force=true 可绕过)。
 */
object LyricsAuto {

    private var cacheDir: File? = null
    private const val MISS_TTL_MS = 3L * 24 * 60 * 60 * 1000
    private val TIMESTAMP = Regex("""\[\d{1,3}:\d{1,2}([.:]\d{1,3})?]""")

    fun init(context: Context) {
        cacheDir = File(context.applicationContext.filesDir, "lyrics-cache")
            .apply { runCatching { mkdirs() } }
    }

    suspend fun fetch(track: Track): String? = fetchWithSource(track)?.text

    suspend fun fetchWithSource(track: Track, force: Boolean = false): LyricsResult? =
        withContext(Dispatchers.IO) {
            // 1) 本地同名 .lrc
            Matcher.readLyrics(track)?.takeIf { it.isNotBlank() }?.let {
                return@withContext LyricsResult(it, "本地", isSynced(it))
            }
            // 2) 缓存(force 时也先用缓存,除非调用方清掉;重试主要绕负缓存)
            readCache(track)?.let { return@withContext it }
            // 3) 负缓存未过期且非强制重试:直接放弃,不打扰网络
            if (!force && isMissFresh(track)) {
                log("负缓存未过期,跳过「${track.displayTitle}」")
                return@withContext null
            }

            var plainFallback: LyricsResult? = null
            fun consider(source: String, raw: String?): LyricsResult? {
                val cleaned = Matcher.cleanedLyrics(raw) ?: return null
                val result = LyricsResult(cleaned, source, isSynced(cleaned))
                if (result.synced) return result
                if (plainFallback == null) {
                    plainFallback = result
                    log("$source 只有纯文本,继续找同步版")
                }
                return null
            }

            // 4) 原音源自带歌词
            val native: Pair<String, String?>? = when (track.source) {
                Source.SUBSONIC ->
                    "私人服务器" to runCatching { Subsonic.lyrics(track) }.getOrNull()
                Source.QOBUZ ->
                    "Qobuz" to runCatching { Qobuz.lyrics(track) }.getOrNull()
                Source.TIDAL ->
                    "Tidal" to runCatching { TidalService.lyrics(track) }.getOrNull()
                Source.DEEZER ->
                    "Deezer" to runCatching { DeezerService.lyrics(track) }.getOrNull()
                Source.LOCAL -> null
            }
            if (native != null) {
                consider(native.first, native.second)?.let { return@withContext finish(track, it) }
            }

            // 5) 在线补全:LRCLIB → 网易云 → QQ(复用 Matcher 现有能力)
            val artist = if (track.artist == "未知歌手") "" else track.artist
            val online: List<Pair<String, suspend () -> String?>> = listOf(
                "LRCLIB" to { Matcher.fetchLrclib(artist, track.title, track.durationSec) },
                "网易云" to { Matcher.fetchNeteaseLyrics(artist, track.title, track.durationSec) },
                "QQ 音乐" to { Matcher.fetchQQLyrics(artist, track.title, track.durationSec) },
            )
            for ((source, fetch) in online) {
                val raw = runCatching { fetch() }.getOrNull()
                if (raw.isNullOrBlank()) {
                    log("$source 没找到「${track.displayTitle}」")
                    continue
                }
                consider(source, raw)?.let { return@withContext finish(track, it) }
            }

            // 6) 纯文本兜底;连纯文本都没有才记负缓存
            plainFallback?.let { return@withContext finish(track, it) }
            writeMiss(track)
            log("没找到歌词「${track.displayTitle} - ${track.displayArtist}」,负缓存 3 天")
            null
        }

    fun isSynced(text: String): Boolean = TIMESTAMP.containsMatchIn(text)

    /** 手动重试前清掉该歌的负缓存(缓存歌词保留) */
    fun clearMiss(track: Track) {
        runCatching { missFile(track)?.delete() }
    }

    private fun finish(track: Track, result: LyricsResult): LyricsResult {
        writeCache(track, result)
        runCatching { missFile(track)?.delete() }
        log("拿到歌词「${track.displayTitle}」来源=${result.source} 同步=${if (result.synced) "是" else "否"}")
        return result
    }

    // MARK: 缓存文件

    private fun cacheKey(track: Track): String {
        val identity = when {
            track.source != Source.LOCAL && track.sourceId.isNotBlank() ->
                "${track.source.name.lowercase()}:${track.sourceId}"
            track.localPath != null -> "local:${track.localPath}"
            else -> "${NameMatch.norm(track.title)}|${NameMatch.norm(track.artist)}|${track.durationSec}"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun cacheFile(track: Track): File? =
        cacheDir?.let { File(it, cacheKey(track) + ".lrc") }

    private fun metaFile(track: Track): File? =
        cacheDir?.let { File(it, cacheKey(track) + ".src") }

    private fun missFile(track: Track): File? =
        cacheDir?.let { File(it, cacheKey(track) + ".miss") }

    private fun readCache(track: Track): LyricsResult? = runCatching {
        val file = cacheFile(track)?.takeIf { it.isFile && it.length() > 0 }
            ?: return null
        val text = file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } ?: return null
        val source = metaFile(track)?.takeIf { it.isFile }
            ?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotBlank() }
        LyricsResult(text, if (source != null) "缓存 · $source" else "缓存", isSynced(text))
    }.getOrNull()

    private fun writeCache(track: Track, result: LyricsResult) {
        runCatching {
            cacheDir?.mkdirs()
            cacheFile(track)?.writeText(result.text, Charsets.UTF_8)
            metaFile(track)?.writeText(result.source, Charsets.UTF_8)
        }
    }

    private fun isMissFresh(track: Track): Boolean = runCatching {
        val file = missFile(track)?.takeIf { it.isFile } ?: return false
        val at = file.readText(Charsets.UTF_8).trim().toLongOrNull()
            ?: file.lastModified()
        System.currentTimeMillis() - at < MISS_TTL_MS
    }.getOrDefault(false)

    private fun writeMiss(track: Track) {
        runCatching {
            cacheDir?.mkdirs()
            missFile(track)?.writeText(
                System.currentTimeMillis().toString(), Charsets.UTF_8)
        }
    }

    private fun log(msg: String) {
        runCatching { AppLog.log("歌词", msg) }
    }
}
