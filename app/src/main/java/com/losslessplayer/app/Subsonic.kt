package com.losslessplayer.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 私人音乐服务器(Subsonic / OpenSubsonic 协议,Navidrome 等),移植 iOS Subsonic.swift。
 * - 认证用 token 方式:u + t=md5(密码+salt) + s + v=1.16.1 + c=LosslessPlayer + f=json,
 *   密码本身不上网(但 http 明文链路上 token 可被截获重放,建议走 Tailscale 或 https)。
 * - 配置(地址/用户名/密码/服务器信息)存 EncryptedSharedPreferences。
 * - 播放走 stream 接口 format=raw,原始文件不转码(FLAC 原样)。
 * - 所有接口失败返回空/null 不抛,只有 testAndSave 用 Result 带回错误信息给设置页。
 */
object Subsonic {

    private data class Config(val baseUrl: String, val username: String, val password: String) {
        val isValid: Boolean get() = baseUrl.isNotEmpty() && username.isNotEmpty() && password.isNotEmpty()
    }

    private class SubsonicException(message: String) : Exception(message)

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var config: Config? = null

    /** ping 成功后记下的服务器信息,如 "Navidrome 0.54.5",未配置为空 */
    @Volatile var serverInfo: String = ""
        private set

    val isConfigured: Boolean get() = config?.isValid == true
    val baseUrl: String get() = config?.baseUrl ?: ""
    val username: String get() = config?.username ?: ""

    /** 启动时调用一次:从加密存储恢复配置。旧数据损坏/类型不符一律清掉,绝不闪退。 */
    fun init(context: Context) {
        runCatching {
            val p = openPrefs(context.applicationContext)
            prefs = p
            val url = runCatching { p.getString(KEY_URL, "") }.getOrNull() ?: ""
            val user = runCatching { p.getString(KEY_USER, "") }.getOrNull() ?: ""
            val pass = runCatching { p.getString(KEY_PASS, "") }.getOrNull() ?: ""
            config = if (url.isNotEmpty() && user.isNotEmpty() && pass.isNotEmpty()) {
                Config(url, user, pass)
            } else null
            serverInfo = if (config != null) {
                runCatching { p.getString(KEY_INFO, "") }.getOrNull() ?: ""
            } else ""
        }.onFailure {
            prefs = null; config = null; serverInfo = ""
            runCatching { context.applicationContext.deleteSharedPreferences("subsonic") }
        }
    }

    /**
     * 测试连接并保存:ping 成功才落盘,返回服务器信息文字。
     * 失败返回 Result.failure,message 是可直接展示的中文原因(同 iOS userMessage)。
     */
    suspend fun testAndSave(url: String, user: String, pass: String): Result<String> =
        withContext(Dispatchers.IO) {
            val candidate = Config(normalize(url), user.trim(), pass)
            if (!candidate.isValid) {
                return@withContext Result.failure(
                    SubsonicException("服务器地址、用户名、密码都要填")
                )
            }
            try {
                val info = ping(candidate)
                config = candidate
                serverInfo = info
                prefs?.edit()
                    ?.putString(KEY_URL, candidate.baseUrl)
                    ?.putString(KEY_USER, candidate.username)
                    ?.putString(KEY_PASS, candidate.password)
                    ?.putString(KEY_INFO, info)
                    ?.apply()
                Result.success(info)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** 断开并清除配置(已下载进音乐库的歌不受影响) */
    fun clear() {
        config = null
        serverInfo = ""
        prefs?.edit()?.clear()?.apply()
    }

    // MARK: - 搜索 / 浏览(失败静默返回空)

    suspend fun search(query: String): List<Track> {
        val cfg = config?.takeIf { it.isValid } ?: return emptyList()
        val resp = runCatching {
            call(cfg, "search3.view", mapOf(
                "query" to query, "songCount" to "50",
                "artistCount" to "0", "albumCount" to "0",
            ))
        }.getOrNull() ?: return emptyList()
        val songs = resp.optJSONObject("searchResult3")?.optJSONArray("song") ?: return emptyList()
        return songs.objects().mapNotNull { songTrack(it, cfg) }
    }

    /** 专辑列表:type = newest(最新入库)/ random(随机)/ alphabeticalByName(全部按名) */
    suspend fun albums(type: String): List<AlbumItem> {
        val cfg = config?.takeIf { it.isValid } ?: return emptyList()
        val size = if (type == "alphabeticalByName") 500 else 100
        val resp = runCatching {
            call(cfg, "getAlbumList2.view", mapOf("type" to type, "size" to size.toString()))
        }.getOrNull() ?: return emptyList()
        val list = resp.optJSONObject("albumList2")?.optJSONArray("album") ?: return emptyList()
        return list.objects().mapNotNull { albumItem(it, cfg) }
    }

    suspend fun artists(): List<ArtistItem> {
        val cfg = config?.takeIf { it.isValid } ?: return emptyList()
        val resp = runCatching { call(cfg, "getArtists.view") }.getOrNull() ?: return emptyList()
        val indexes = resp.optJSONObject("artists")?.optJSONArray("index") ?: return emptyList()
        val result = mutableListOf<ArtistItem>()
        for (index in indexes.objects()) {
            for (item in index.optJSONArray("artist")?.objects().orEmpty()) {
                val id = item.jStr("id") ?: continue
                // 歌手名兜底:name -> title -> 未知歌手,不因名字为空丢弃
                val name = item.jStr("name") ?: item.jStr("title") ?: "未知歌手"
                result += ArtistItem(
                    id = id, name = name,
                    coverUrl = coverUrl(cfg, item.jStr("coverArt")),
                    source = Source.SUBSONIC,
                    albumCount = item.jInt("albumCount"),
                )
            }
        }
        return result
    }

    /** 某歌手的专辑 */
    suspend fun artistAlbums(artistId: String): List<AlbumItem> {
        val cfg = config?.takeIf { it.isValid } ?: return emptyList()
        val resp = runCatching {
            call(cfg, "getArtist.view", mapOf("id" to artistId))
        }.getOrNull() ?: return emptyList()
        val list = resp.optJSONObject("artist")?.optJSONArray("album") ?: return emptyList()
        return list.objects().mapNotNull { albumItem(it, cfg) }
    }

    /** 某专辑的曲目 */
    suspend fun albumTracks(albumId: String): List<Track> {
        val cfg = config?.takeIf { it.isValid } ?: return emptyList()
        val resp = runCatching {
            call(cfg, "getAlbum.view", mapOf("id" to albumId))
        }.getOrNull() ?: return emptyList()
        val songs = resp.optJSONObject("album")?.optJSONArray("song") ?: return emptyList()
        return songs.objects().mapNotNull { songTrack(it, cfg) }
    }

    // MARK: - 播放地址 / 封面 / 歌词

    /** stream 接口 format=raw:原始文件不转码。同步拼 URL,未配置/无 id 返回 null */
    fun streamUrl(track: Track): String? {
        val cfg = config?.takeIf { it.isValid } ?: return null
        if (track.sourceId.isEmpty()) return null
        return apiUrl(cfg, "stream.view", mapOf(
            "id" to track.sourceId, "format" to "raw", "estimateContentLength" to "true",
        ))
    }

    fun coverUrl(coverArtId: String, size: Int = 600): String? {
        val cfg = config?.takeIf { it.isValid } ?: return null
        return coverUrl(cfg, coverArtId, size)
    }

    /**
     * 歌词:先试 OpenSubsonic 同步歌词(getLyricsBySongId,拼成 LRC),
     * 再试经典 getLyrics;都没有返回 null,靠联网补全兜底。
     */
    suspend fun lyrics(track: Track): String? {
        val cfg = config?.takeIf { it.isValid } ?: return null
        if (track.sourceId.isNotEmpty()) {
            val resp = runCatching {
                call(cfg, "getLyricsBySongId.view", mapOf("id" to track.sourceId))
            }.getOrNull()
            val lines = resp?.optJSONObject("lyricsList")
                ?.optJSONArray("structuredLyrics")?.optJSONObject(0)
                ?.optJSONArray("line")
            if (lines != null && lines.length() > 0) {
                val lrc = lines.objects().mapNotNull { line ->
                    val text = line.jStr("value") ?: return@mapNotNull null
                    val totalSec = line.jDouble("start") / 1000.0
                    val m = (totalSec / 60).toInt()
                    val s = totalSec - m * 60
                    "[%02d:%05.2f]%s".format(m, s, text)
                }
                if (lrc.isNotEmpty()) return lrc.joinToString("\n")
            }
        }
        val resp = runCatching {
            call(cfg, "getLyrics.view", mapOf("artist" to track.artist, "title" to track.title))
        }.getOrNull()
        val text = resp?.optJSONObject("lyrics")?.jStr("value")
        return text?.takeIf { it.isNotBlank() }
    }

    // MARK: - 内部

    private const val KEY_URL = "url"
    private const val KEY_USER = "user"
    private const val KEY_PASS = "pass"
    private const val KEY_INFO = "server_info"

    private fun openPrefs(context: Context): SharedPreferences {
        // 同 Qobuz:解密异常发生在读取时,创建后探读全部条目,
        // 旧 keyset 损坏/密钥失效就清掉重建,还不行退回普通存储,绝不抛到启动路径。
        fun createEncrypted(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val p = EncryptedSharedPreferences.create(
                context, "subsonic", masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            p.all // 探读:触发全部条目解密
            return p
        }
        return runCatching { createEncrypted() }
            .recoverCatching {
                runCatching { context.deleteSharedPreferences("subsonic") }
                createEncrypted()
            }
            .getOrElse {
                // Keystore 异常时退回普通存储,保证功能可用(密码明文,仅极端情况)
                context.getSharedPreferences("subsonic_plain", Context.MODE_PRIVATE)
            }
    }

    /** 规范化用户输入:没写协议补 http://,去掉尾部斜杠和空白 */
    private fun normalize(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (!s.contains("://")) s = "http://$s"
        while (s.endsWith("/")) s = s.dropLast(1)
        return s
    }

    /** 组装带认证参数的接口 URL。salt 每次随机,token = md5(密码+salt);支持反向代理子路径 */
    private fun apiUrl(cfg: Config, endpoint: String, params: Map<String, String> = emptyMap()): String {
        val salt = (1..8).map { SALT_CHARS.random() }.joinToString("")
        val query = LinkedHashMap<String, String>()
        query["u"] = cfg.username
        query["t"] = Net.md5(cfg.password + salt)
        query["s"] = salt
        query["v"] = "1.16.1"
        query["c"] = "LosslessPlayer"
        query["f"] = "json"
        query.putAll(params)
        val qs = query.entries.joinToString("&") { "${it.key}=${Net.enc(it.value)}" }
        return "${cfg.baseUrl}/rest/$endpoint?$qs"
    }

    /** 调接口拿 subsonic-response;失败抛 SubsonicException(中文原因) */
    private suspend fun call(
        cfg: Config, endpoint: String, params: Map<String, String> = emptyMap(),
    ): JSONObject {
        val root = Net.getJson(apiUrl(cfg, endpoint, params))
            ?: throw SubsonicException(
                "连不上服务器。检查服务器开着没、手机和服务器在不在同一网络(Tailscale 开着没),地址格式如 http://100.x.x.x:4533"
            )
        val resp = root.optJSONObject("subsonic-response")
            ?: throw SubsonicException("服务器返回的不是 Subsonic 协议数据,地址可能填错了")
        if (resp.jStr("status") != "ok") {
            val err = resp.optJSONObject("error")
            val code = err?.jInt("code") ?: 0
            val message = err?.jStr("message") ?: "未知错误"
            throw SubsonicException(when (code) {
                40 -> "用户名或密码不对"
                41 -> "这个账号不允许 token 登录,去服务器后台打开"
                else -> "服务器返回错误($code):$message"
            })
        }
        return resp
    }

    /** ping 成功返回服务器信息文字,如 "Navidrome 0.54.5" */
    private suspend fun ping(cfg: Config): String {
        val resp = call(cfg, "ping.view")
        val type = resp.jStr("type")?.replaceFirstChar { it.uppercase() }
        val serverVersion = resp.jStr("serverVersion")
        val apiVersion = resp.jStr("version")
        return when {
            type != null && serverVersion != null -> "$type $serverVersion"
            type != null && apiVersion != null -> "$type(协议 $apiVersion)"
            apiVersion != null -> "Subsonic 协议 $apiVersion"
            else -> "连接成功"
        }
    }

    private fun coverUrl(cfg: Config, coverArt: String?, size: Int = 600): String? {
        if (coverArt.isNullOrEmpty()) return null
        return apiUrl(cfg, "getCoverArt.view", mapOf("id" to coverArt, "size" to size.toString()))
    }

    private fun albumItem(item: JSONObject, cfg: Config): AlbumItem? {
        val id = item.jStr("id") ?: return null
        // 专辑名兜底:name -> title -> 未知专辑,绝不空白/丢弃
        val name = item.jStr("name") ?: item.jStr("title") ?: "未知专辑"
        val year = item.jInt("year")
        return AlbumItem(
            id = id, title = name,
            artist = item.jStr("artist") ?: item.jStr("displayArtist")
                ?: item.jStr("albumArtist") ?: "未知歌手",
            coverUrl = coverUrl(cfg, item.jStr("coverArt")),
            source = Source.SUBSONIC,
            year = if (year > 0) year.toString() else "",
        )
    }

    private fun songTrack(item: JSONObject, cfg: Config): Track? {
        val id = item.jStr("id") ?: return null
        val path = item.jStr("path")
        // 歌名兜底:title -> name -> path 文件名去扩展名 -> 未知歌曲,不因名字为空丢歌
        val title = item.jStr("title") ?: item.jStr("name")
            ?: fileNameFromPath(path) ?: "未知歌曲"
        val suffix = (item.jStr("suffix") ?: "flac").lowercase()
        val bitRate = item.jInt("bitRate")
        val lossless = suffix in LOSSLESS_SUFFIXES
        val label = if (lossless) suffix.uppercase()
        else suffix.uppercase() + if (bitRate > 0) " ${bitRate}k" else ""
        return Track(
            title = title,
            artist = item.jStr("artist") ?: item.jStr("displayArtist")
                ?: item.jStr("albumArtist") ?: "未知歌手",
            // 专辑兜底:album -> albumName -> path 上级文件夹 -> 未知专辑
            album = item.jStr("album") ?: item.jStr("albumName")
                ?: parentFolderFromPath(path) ?: "未知专辑",
            durationSec = item.jInt("duration"),
            source = Source.SUBSONIC,
            sourceId = id,
            extra = suffix,
            coverUrl = coverUrl(cfg, item.jStr("coverArt")),
            quality = label,
        )
    }

    /** path 兜底:文件名去扩展名(如 "陈奕迅 - 十年.flac" -> "陈奕迅 - 十年") */
    private fun fileNameFromPath(path: String?): String? {
        val last = path?.replace('\\', '/')?.substringAfterLast('/')?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val dot = last.lastIndexOf('.')
        val name = (if (dot > 0) last.substring(0, dot) else last).trim()
        return name.takeIf { it.isNotEmpty() }
    }

    /** path 兜底:上一级文件夹名(常是专辑名) */
    private fun parentFolderFromPath(path: String?): String? {
        val normalized = path?.replace('\\', '/')?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() } ?: return null
        if ('/' !in normalized) return null
        val parent = normalized.substringBeforeLast('/').substringAfterLast('/').trim()
        return parent.takeIf { it.isNotEmpty() }
    }

    private const val SALT_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
    private val LOSSLESS_SUFFIXES = setOf("flac", "wav", "aiff", "aif", "alac", "ape")
}

// org.json 小工具(文件私有):字段缺失/为 null/空白串统一按 null 处理(去首尾空白),
// 数字字段容忍字符串;歌名等字段为空白时上层兜底链才能接得住
private fun JSONObject.jStr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = opt(key) ?: return null
    val s = v.toString().trim()
    return s.takeIf { it.isNotEmpty() }
}

private fun JSONObject.jInt(key: String): Int = when (val v = opt(key)) {
    is Number -> v.toInt()
    is String -> v.toIntOrNull() ?: 0
    else -> 0
}

private fun JSONObject.jDouble(key: String): Double = when (val v = opt(key)) {
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull() ?: 0.0
    else -> 0.0
}

private fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }
