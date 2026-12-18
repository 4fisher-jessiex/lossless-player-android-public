package com.losslessplayer.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Qobuz 音源,移植 iOS QobuzService.swift 的 API 层。
 * - 登录只走 USER_ID + token(邮箱密码已被 Qobuz 停用);内置 app 凭证照 iOS 默认配置。
 * - BuildConfig 内置了 USER_ID/token 时打开即登录(builtIn=true);
 *   否则手动填写,存 EncryptedSharedPreferences。退出登录后内置账号也停用,
 *   重新手动登录才恢复。
 * - 搜索四类不用签名;getFileUrl/歌词要 md5 签名;音质 27->7->6->5 降档。
 * - 失败返回空/null 不抛,只有 login 用 Result 带回中文错误给登录页。
 */
object Qobuz {

    private const val BASE = "https://www.qobuz.com/api.json/0.2"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/110.0"
    // 网页播放器 bundle 里抓到的凭证(同 iOS 版默认配置),Qobuz 换版后会轮换
    private val APP_ID get() = BuildConfig.QOBUZ_APP_ID
    private val APP_SECRET get() = BuildConfig.QOBUZ_APP_SECRET

    private data class Creds(val userId: String, val token: String)

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var manual: Creds? = null
    @Volatile private var builtInDisabled = false

    /** APK 里内置了 USER_ID/token(CI 注入) */
    val builtIn: Boolean
        get() = BuildConfig.QOBUZ_USER_ID.isNotBlank() && BuildConfig.QOBUZ_TOKEN.isNotBlank()

    private val creds: Creds?
        get() = manual ?: if (builtIn && !builtInDisabled) {
            Creds(BuildConfig.QOBUZ_USER_ID.trim(), BuildConfig.QOBUZ_TOKEN.trim())
        } else null

    val isLoggedIn: Boolean get() = creds != null

    /** 启动时调用一次:恢复手动填写的登录态。旧数据损坏/类型不符一律清掉,绝不闪退。 */
    fun init(context: Context) {
        runCatching {
            val p = openPrefs(context.applicationContext)
            prefs = p
            val uid = runCatching { p.getString(KEY_UID, "") }.getOrNull() ?: ""
            val token = runCatching { p.getString(KEY_TOKEN, "") }.getOrNull() ?: ""
            manual = if (uid.isNotEmpty() && token.isNotEmpty()) Creds(uid, token) else null
            builtInDisabled =
                runCatching { p.getBoolean(KEY_BUILTIN_DISABLED, false) }.getOrDefault(false)
        }.onFailure {
            // 加密存储彻底坏了:清掉重建,退回内置账号/未登录状态
            prefs = null; manual = null; builtInDisabled = false
            runCatching { context.applicationContext.deleteSharedPreferences("qobuz") }
        }
    }

    /** token 登录:调 /user/login 验证,成功才落盘 */
    suspend fun login(userId: String, token: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val candidate = Creds(userId.trim(), token.trim())
            if (candidate.userId.isEmpty() || candidate.token.isEmpty()) {
                return@withContext Result.failure(Exception("先填 USER_ID 和 token"))
            }
            val resp = get(
                "/user/login",
                mapOf("user_id" to candidate.userId, "user_auth_token" to candidate.token),
                token = null,
            ) ?: return@withContext Result.failure(
                Exception("登录失败:USER_ID 或 token 不对,或网络不通")
            )
            val fresh = resp.qStr("user_auth_token") ?: candidate.token
            manual = Creds(candidate.userId, fresh)
            builtInDisabled = false
            prefs?.edit()
                ?.putString(KEY_UID, candidate.userId)
                ?.putString(KEY_TOKEN, fresh)
                ?.putBoolean(KEY_BUILTIN_DISABLED, false)
                ?.apply()
            Result.success(Unit)
        }

    /** 退出:清手动登录;内置账号也停用,直到下次手动登录 */
    fun logout() {
        manual = null
        builtInDisabled = true
        prefs?.edit()?.clear()?.putBoolean(KEY_BUILTIN_DISABLED, true)?.apply()
    }

    // MARK: - 搜索(四类并发,Algolia 400 等 3 秒重试一次,同 iOS)

    suspend fun searchTracks(query: String): List<Track> {
        val c = creds ?: return emptyList()
        val items = searchItems("/track/search", "tracks", query, c) ?: return emptyList()
        return dedupTracks(items.mapNotNull { trackItem(it) })
    }

    suspend fun searchAll(query: String): QSearch = coroutineScope {
        val c = creds ?: return@coroutineScope QSearch()
        val tracks = async { searchTracks(query) }
        val albums = async {
            val items = searchItems("/album/search", "albums", query, c).orEmpty()
            dedupById(items.mapNotNull { albumItem(it) })
        }
        val artists = async {
            val items = searchItems("/artist/search", "artists", query, c).orEmpty()
            dedupById(items.mapNotNull { artistItem(it) })
        }
        val playlists = async {
            val items = searchItems("/playlist/search", "playlists", query, c).orEmpty()
            dedupById(items.mapNotNull { playlistItem(it) })
        }
        QSearch(tracks.await(), albums.await(), artists.await(), playlists.await())
    }

    /** 专辑曲目 */
    suspend fun albumTracks(albumId: String): List<Track> {
        val c = creds ?: return emptyList()
        val resp = get("/album/get", mapOf("album_id" to albumId, "limit" to "1200"), c.token)
            ?: return emptyList()
        val albumTitle = resp.qStr("title") ?: "未知专辑"
        val albumArtist = resp.optJSONObject("artist")?.qStr("name") ?: "未知歌手"
        val cover = imageUrl(resp.optJSONObject("image"))
        val items = resp.optJSONObject("tracks")?.optJSONArray("items") ?: return emptyList()
        return items.qObjects().mapNotNull { item ->
            val id = item.qStr("id") ?: return@mapNotNull null
            val title = item.qStr("title") ?: return@mapNotNull null
            Track(
                title = title,
                artist = item.optJSONObject("performer")?.qStr("name") ?: albumArtist,
                album = albumTitle,
                durationSec = item.qInt("duration"),
                source = Source.QOBUZ,
                sourceId = id,
                coverUrl = cover,
                quality = "FLAC",
            )
        }
    }

    /** 歌手专辑 */
    suspend fun artistAlbums(artistId: String): List<AlbumItem> {
        val c = creds ?: return emptyList()
        val resp = get(
            "/artist/get",
            mapOf("artist_id" to artistId, "extra" to "albums", "limit" to "500", "offset" to "0"),
            c.token,
        ) ?: return emptyList()
        val items = resp.optJSONObject("albums")?.optJSONArray("items") ?: return emptyList()
        return dedupById(items.qObjects().mapNotNull { albumItem(it) })
    }

    /** 歌单曲目:tracks 有时为空(接口改动),这时按 track_ids 逐个调 track/get */
    suspend fun playlistTracks(playlistId: String): List<Track> {
        val c = creds ?: return emptyList()
        val resp = get(
            "/playlist/get",
            mapOf(
                "playlist_id" to playlistId, "extra" to "tracks,track_ids",
                "limit" to "500", "offset" to "0",
            ),
            c.token,
        ) ?: return emptyList()
        val items = resp.optJSONObject("tracks")?.optJSONArray("items")
        if (items != null && items.length() > 0) {
            return items.qObjects().mapNotNull { trackItem(it) }
        }
        val ids = resp.optJSONArray("track_ids") ?: return emptyList()
        val result = mutableListOf<Track>()
        for (i in 0 until minOf(ids.length(), 100)) {
            val id = ids.opt(i)?.toString()?.takeIf { it.isNotEmpty() } ?: continue
            val t = get("/track/get", mapOf("track_id" to id), c.token) ?: continue
            trackItem(t)?.let { result += it }
        }
        return result
    }

    // MARK: - 发现页官方推荐(失败返回空,板块静默隐藏)

    suspend fun featuredNewAlbums(): List<AlbumItem> = featuredAlbums("new-releases")
    suspend fun featuredHotAlbums(): List<AlbumItem> = featuredAlbums("most-streamed")

    suspend fun featuredPlaylists(): List<PlaylistItem> {
        val c = creds ?: return emptyList()
        val resp = get(
            "/playlist/getFeatured",
            mapOf("type" to "editor-picks", "genre_ids" to "", "limit" to "20", "offset" to "0"),
            c.token,
        ) ?: return emptyList()
        val items = resp.optJSONObject("playlists")?.optJSONArray("items") ?: return emptyList()
        return dedupById(items.qObjects().mapNotNull { playlistItem(it) })
    }

    private suspend fun featuredAlbums(type: String): List<AlbumItem> {
        val c = creds ?: return emptyList()
        val resp = get(
            "/album/getFeatured",
            mapOf("type" to type, "genre_ids" to "", "limit" to "20", "offset" to "0"),
            c.token,
        ) ?: return emptyList()
        val items = resp.optJSONObject("albums")?.optJSONArray("items") ?: return emptyList()
        return dedupById(items.qObjects().mapNotNull { albumItem(it) })
    }

    // MARK: - 播放地址 / 歌词 / 匹配

    /** 流播地址:getFileUrl 签名,音质 27->7->6->5 降档(FLAC 24/192 最高) */
    suspend fun streamUrl(track: Track): String? {
        val c = creds ?: return null
        if (track.sourceId.isEmpty()) return null
        for (formatId in listOf("27", "7", "6", "5")) {
            val ts = (System.currentTimeMillis() / 1000).toString()
            val sig = Net.md5(
                "trackgetFileUrlformat_id${formatId}intentstream" +
                    "track_id${track.sourceId}$ts$APP_SECRET"
            )
            val resp = get(
                "/track/getFileUrl",
                mapOf(
                    "track_id" to track.sourceId, "format_id" to formatId,
                    "intent" to "stream", "request_ts" to ts, "request_sig" to sig,
                ),
                c.token,
            ) ?: continue
            resp.qStr("url")?.let { return it }
        }
        return null
    }

    /**
     * 歌词两步:签名 /track/lyricsUrl 拿预签名 CDN 链接,再裸 GET 拿内容。
     * wsync/lsync 逐行同步拼成 LRC;plain 纯文本。没有歌词返回 null。
     */
    suspend fun lyrics(track: Track): String? {
        val c = creds ?: return null
        if (track.sourceId.isEmpty()) return null
        val ts = (System.currentTimeMillis() / 1000).toString()
        val sig = Net.md5("tracklyricsUrltrack_id${track.sourceId}$ts$APP_SECRET")
        val env = get(
            "/track/lyricsUrl",
            mapOf("track_id" to track.sourceId, "request_ts" to ts, "request_sig" to sig),
            c.token,
        ) ?: return null
        val url = env.qStr("lyrics_url") ?: return null
        val doc = Net.getJson(url) ?: return null
        val original = doc.optJSONObject("original") ?: return null
        val lines = original.optJSONArray("lines") ?: return null
        val type = original.qStr("type") ?: ""
        if (type == "wsync" || type == "lsync") {
            val lrc = lines.qObjects().mapNotNull { line ->
                val text = line.qStr("line")?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                if (!line.has("start") || line.isNull("start")) return@mapNotNull null
                val ms = line.qInt("start")
                "[%02d:%02d.%02d]%s".format(ms / 60000, (ms / 1000) % 60, (ms % 1000) / 10, text)
            }
            if (lrc.isNotEmpty()) return lrc.joinToString("\n")
        }
        val plain = (0 until lines.length()).mapNotNull { i ->
            lines.optJSONObject(i)?.qStr("line") ?: lines.optString(i).takeIf { it.isNotEmpty() }
        }
        return collapseBlankLines(plain).takeIf { it.isNotBlank() }
    }

    /** 榜单/换源匹配:按「歌名 歌手」搜,挑最像的一首,分数不够返回 null */
    suspend fun resolveMatch(title: String, artist: String): Track? {
        if (!isLoggedIn) return null
        val query = "$title $artist".trim()
        val cands = searchTracks(query).filter { it.sourceId.isNotBlank() }
        return NameMatch.best(title, artist, cands)
    }

    // MARK: - 内部

    private const val KEY_UID = "user_id"
    private const val KEY_TOKEN = "token"
    private const val KEY_BUILTIN_DISABLED = "builtin_disabled"

    private fun openPrefs(context: Context): SharedPreferences {
        // EncryptedSharedPreferences 的解密异常发生在 getString 时,不在 create 时:
        // 创建后立刻探读一次,旧 keyset 损坏/密钥失效在这里暴露,清掉重建一次,
        // 还不行就退回普通存储。启动路径绝不让它抛出去。
        fun createEncrypted(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val p = EncryptedSharedPreferences.create(
                context, "qobuz", masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            p.all // 探读:触发全部条目解密,坏数据在这里抛
            return p
        }
        return runCatching { createEncrypted() }
            .recoverCatching {
                runCatching { context.deleteSharedPreferences("qobuz") }
                createEncrypted()
            }
            .getOrElse {
                context.getSharedPreferences("qobuz_plain", Context.MODE_PRIVATE)
            }
    }

    /** 带 X-App-Id (+token) 的 GET;非 200 返回 null */
    private suspend fun get(
        path: String,
        query: Map<String, String>,
        token: String?,
    ): JSONObject? {
        val qs = query.entries.joinToString("&") { "${it.key}=${Net.enc(it.value)}" }
        val headers = mutableMapOf("User-Agent" to UA, "X-App-Id" to APP_ID)
        if (token != null) headers["X-User-Auth-Token"] = token
        return Net.getJson("$BASE$path?$qs", headers)
    }

    /** 搜索接口偶尔报 400 Algolia,等 3 秒重试一次(同 iOS/streamrip) */
    private suspend fun searchItems(
        path: String,
        key: String,
        query: String,
        c: Creds,
    ): List<JSONObject>? {
        val params = mapOf("query" to query, "limit" to "20", "offset" to "0")
        var resp = get(path, params, c.token)
        if (resp == null) {
            delay(3_000)
            resp = get(path, params, c.token)
        }
        return resp?.optJSONObject(key)?.optJSONArray("items")?.qObjects()
    }

    private fun imageUrl(image: JSONObject?): String? =
        image?.qStr("large") ?: image?.qStr("small") ?: image?.qStr("thumbnail")

    private fun trackItem(item: JSONObject): Track? {
        val id = item.qStr("id") ?: return null
        val title = item.qStr("title") ?: return null
        val album = item.optJSONObject("album")
        return Track(
            title = title,
            artist = item.optJSONObject("performer")?.qStr("name") ?: "未知歌手",
            album = album?.qStr("title") ?: "未知专辑",
            durationSec = item.qInt("duration"),
            source = Source.QOBUZ,
            sourceId = id,
            coverUrl = imageUrl(album?.optJSONObject("image")),
            quality = "FLAC",
        )
    }

    private fun albumItem(item: JSONObject): AlbumItem? {
        val id = item.qStr("id") ?: return null
        val title = item.qStr("title") ?: return null
        val date = item.qStr("release_date_original") ?: item.qStr("released_at") ?: ""
        return AlbumItem(
            id = id,
            title = title,
            artist = item.optJSONObject("artist")?.qStr("name") ?: "",
            coverUrl = imageUrl(item.optJSONObject("image")),
            source = Source.QOBUZ,
            year = date.take(4).takeIf { it.all(Char::isDigit) } ?: "",
        )
    }

    private fun artistItem(item: JSONObject): ArtistItem? {
        val id = item.qStr("id") ?: return null
        val name = item.qStr("name") ?: return null
        return ArtistItem(
            id = id,
            name = name,
            coverUrl = imageUrl(item.optJSONObject("image")),
            source = Source.QOBUZ,
            albumCount = item.qInt("albums_count"),
        )
    }

    private fun playlistItem(item: JSONObject): PlaylistItem? {
        val id = item.qStr("id") ?: return null
        val title = item.qStr("name") ?: return null
        val cover = imageUrl(item.optJSONObject("image"))
            ?: item.optJSONArray("image_rectangle")?.optString(0)?.takeIf { it.isNotEmpty() }
        return PlaylistItem(
            id = id,
            title = title,
            coverUrl = cover,
            source = Source.QOBUZ,
            trackCount = item.qInt("tracks_count"),
        )
    }

    /** 同一首歌多版本去重:歌名+歌手+专辑+时长全同只留第一条 */
    private fun dedupTracks(tracks: List<Track>): List<Track> {
        val seen = mutableSetOf<String>()
        return tracks.filter {
            seen.add("${it.title}|${it.artist}|${it.album}|${it.durationSec}")
        }
    }

    private fun <T> dedupById(items: List<T>, id: (T) -> String): List<T> {
        val seen = mutableSetOf<String>()
        return items.filter { seen.add(id(it)) }
    }

    private fun dedupById(items: List<AlbumItem>): List<AlbumItem> = dedupById(items) { it.id }
    @JvmName("dedupArtistsById")
    private fun dedupById(items: List<ArtistItem>): List<ArtistItem> = dedupById(items) { it.id }
    @JvmName("dedupPlaylistsById")
    private fun dedupById(items: List<PlaylistItem>): List<PlaylistItem> =
        dedupById(items) { it.id }

    private fun collapseBlankLines(lines: List<String>): String {
        val out = mutableListOf<String>()
        var lastBlank = true
        for (l in lines) {
            if (l.isBlank()) {
                if (!lastBlank) { out += ""; lastBlank = true }
            } else {
                out += l; lastBlank = false
            }
        }
        while (out.lastOrNull() == "") out.removeAt(out.lastIndex)
        return out.joinToString("\n")
    }
}

// org.json 小工具(文件私有)
private fun JSONObject.qStr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val s = opt(key)?.toString() ?: return null
    return s.takeIf { it.isNotEmpty() }
}

private fun JSONObject.qInt(key: String): Int = when (val v = opt(key)) {
    is Number -> v.toInt()
    is String -> v.toIntOrNull() ?: 0
    else -> 0
}

private fun JSONArray.qObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }
