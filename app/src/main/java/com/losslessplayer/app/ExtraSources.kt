package com.losslessplayer.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tidal / Deezer 音源层(移植 iOS ExtraSources.swift)。
 * 用户自己账号凭证,存 EncryptedSharedPreferences,不内置账号:
 * - Tidal:PKCE 登录(login.tidal.com/authorize + android redirect,
 *   同 tidalapi),token 临期用 refresh_token 自动续;
 *   网页版手动粘的 token 取流是 SAMPLE-AES 加密 HLS 播不了,
 *   入口保留但推荐 PKCE 登录。搜索/歌单/歌手走 api.tidal.com/v1,
 *   取流 playbackinfopostpaywall,manifest 三种:
 *   DASH(XML 分片清单)、BTS(JSON 直链)、EMU/HLS(m3u8)。
 * - Deezer:填 ARL cookie,gw-light 会话
 *   ping 拿 sid -> getUserData 拿 checkForm/license_token ->
 *   song.getData 拿 TRACK_TOKEN -> media get_url 逐档
 *   FLAC/MP3_320/MP3_128;文件 Blowfish 条纹加密,
 *   下载侧用 DeezerDecrypt 边下边解密。搜索/榜单走公开 api.deezer.com。
 * - Spotify 按要求不加。
 * 所有接口失败返回空/null 不抛(错误记 AppLog,绝不记凭证)。
 */

/**
 * 取流计划:播放/下载管线按 kind 分流。
 * - DIRECT:url 是音频直链,直接下/播
 * - DASH:manifest 是 MPD 原文,解析分片拼段(url 为空)
 * - HLS:url 是 m3u8,ExoPlayer 原生播;下载拼分段
 * deezerDecrypt=true 时下载数据要过 DeezerDecrypt.decryptChunk,
 * trackId 是解密密钥派生用的歌曲 id(Deezer FALLBACK 替代版时
 * 是替代版的 id,和 track.sourceId 可能不同)。
 */
data class StreamPlan(
    val kind: Kind,
    val url: String = "",
    val manifest: String = "",
    val ext: String = "flac",
    val formatInfo: AudioFormatInfo = AudioFormatInfo(),
    val deezerDecrypt: Boolean = false,
    val trackId: String = "",
) {
    enum class Kind { DIRECT, DASH, HLS }
}

/** 四音源账号自检结果:state = ok/expired/not_configured/unknown */
data class AccountStatus(
    val source: Source,
    val state: String,
    val detail: String,
) {
    val badgeText: String get() = when (state) {
        "ok" -> "正常"
        "expired" -> "已过期"
        "not_configured" -> "未配置"
        else -> "待确认"
    }
}

// MARK: - 内部小工具

private fun JSONObject.xStr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val s = opt(key)?.toString() ?: return null
    return s.takeIf { it.isNotEmpty() && it != "null" }
}

private fun JSONObject.xInt(key: String): Int = when (val v = opt(key)) {
    is Number -> v.toInt()
    is String -> v.toIntOrNull() ?: 0
    else -> 0
}

private fun JSONObject.xLong(key: String): Long = when (val v = opt(key)) {
    is Number -> v.toLong()
    is String -> v.toLongOrNull() ?: 0L
    else -> 0L
}

private fun JSONObject.xBool(key: String): Boolean = when (val v = opt(key)) {
    is Boolean -> v
    is Number -> v.toInt() != 0
    is String -> v == "true" || v == "1"
    else -> false
}

private fun JSONArray.xObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONArray.xStrings(): List<String> =
    (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotEmpty() } }

/** 名字相似度(同 iOS ArtistMatch/nameScore):繁简归一后相等 3 / 包含 2 / 共同前缀>=2 给 1 */
private fun nameScore(a: String, b: String): Int {
    val x = NameMatch.norm(a)
    val y = NameMatch.norm(b)
    if (x.isEmpty() || y.isEmpty()) return 0
    if (x == y) return 3
    if (x.contains(y) || y.contains(x)) return 2
    var common = 0
    for (i in 0 until minOf(x.length, y.length)) {
        if (x[i] == y[i]) common++ else break
    }
    return if (common >= 2) 1 else 0
}

/**
 * 中文歌单筛选(同 iOS ChinesePlaylist):四音源官方推荐多是英文,
 * 发现页另开中文板块——按华语关键词搜歌单,再用标题筛一遍,
 * 只留中文/华语相关的。
 */
private object ChinesePlaylist {
    val keywords = listOf("华语流行", "国语", "中文歌单", "Mandopop")

    fun containsCJK(s: String): Boolean = s.any {
        it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF
    }

    fun matches(vararg texts: String?): Boolean {
        val joined = texts.filterNotNull().joinToString(" ")
        if (containsCJK(joined)) return true
        val lower = joined.lowercase()
        return listOf(
            "mandopop", "c-pop", "cpop", "cantopop", "chinese",
            "mandarin", "cantonese", "taiwan", "hong kong",
        ).any { lower.contains(it) }
    }

    /** 排序分:中文标题最靠前,其次英文华语单 */
    fun score(title: String): Int = if (containsCJK(title)) 0 else 1
}

/**
 * Tidal/Deezer 共用的加密存储(同 Qobuz/Subsonic 的打开方式:
 * 创建后探读,旧 keyset 损坏清掉重建,还不行退回普通存储,
 * 绝不抛到启动路径)。两个服务各 init 一次,清凭证只删自己的键。
 */
private object ExtraPrefs {
    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context): SharedPreferences? {
        prefs?.let { return it }
        val ctx = context.applicationContext
        fun createEncrypted(): SharedPreferences {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val p = EncryptedSharedPreferences.create(
                ctx, "extrasources", masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            p.all // 探读:触发全部条目解密,坏数据在这里抛
            return p
        }
        val opened = runCatching { createEncrypted() }
            .recoverCatching {
                runCatching { ctx.deleteSharedPreferences("extrasources") }
                createEncrypted()
            }
            .getOrElse {
                ctx.getSharedPreferences("extrasources_plain", Context.MODE_PRIVATE)
            }
        prefs = opened
        return opened
    }

    fun get(): SharedPreferences? = prefs
}

private fun SharedPreferences?.readString(key: String): String =
    runCatching { this?.getString(key, "") }.getOrNull() ?: ""

// MARK: - Tidal PKCE 登录(tidalapi 同款)
//
// 网页版 token 取流是 EMU SAMPLE-AES 加密 HLS,播不了;
// PKCE 登录的 token 取流是 BTS 直链 / DASH。参数与
// EbbLabs/python-tidal session.py 一致:authorize 在
// login.tidal.com,redirect 是 tidal.com/android/login/auth,
// 换 token/refresh 都 POST auth.tidal.com/v1/oauth2/token
// (form 编码)。client 凭证是 tidalapi 公开源码里的双层
// base64,运行时解,不在日志/界面出现。

private object TidalAuth {
    const val REDIRECT_URI = "https://tidal.com/android/login/auth"
    private const val TOKEN_URL = "https://auth.tidal.com/v1/oauth2/token"

    private fun decode(a: String, b: String): String = runCatching {
        val da = Base64.decode(a, Base64.DEFAULT)
        val db = Base64.decode(b, Base64.DEFAULT)
        String(Base64.decode(da + db, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")

    val clientId: String
        get() = decode("TmtKRVUxSmtjRXM=", "NWFIRkZRbFJuVlE9PQ==")
    private val clientSecret: String
        get() = decode(
            "ZUdWMVVHMVpOMjVpY0ZvNVNVbGlURUZqVVQ=",
            "a3pjMmhyWVRGV1RtaGxWVUZ4VGpaSlkzTjZhbFJIT0QwPQ==",
        )

    data class Pkce(val verifier: String, val challenge: String, val uniqueKey: String)

    fun makePkce(): Pkce {
        val random = SecureRandom()
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val verifier = base64Url(bytes)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.UTF_8))
        val challenge = base64Url(digest)
        val keyBytes = ByteArray(8).also { random.nextBytes(it) }
        val uniqueKey = keyBytes.joinToString("") { "%02x".format(it) }
        return Pkce(verifier, challenge, uniqueKey)
    }

    private fun base64Url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP)
            .replace('+', '-').replace('/', '_').replace("=", "")

    fun authorizeUrl(pkce: Pkce): String {
        val query = linkedMapOf(
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "client_id" to clientId,
            "lang" to "EN",
            "appMode" to "android",
            "client_unique_key" to pkce.uniqueKey,
            "code_challenge" to pkce.challenge,
            "code_challenge_method" to "S256",
            "restrict_signup" to "true",
        )
        val qs = query.entries.joinToString("&") { "${it.key}=${Net.enc(it.value)}" }
        return "https://login.tidal.com/authorize?$qs"
    }

    data class TokenResult(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long, // unix 秒
        val userId: String,
        val countryCode: String,
    )

    /** authorization_code 换 token(scope 与 tidalapi 一致) */
    suspend fun exchange(code: String, pkce: Pkce): TokenResult? {
        AppLog.log("Tidal", "PKCE 换 token")
        return postToken(
            linkedMapOf(
                "code" to code,
                "client_id" to clientId,
                "grant_type" to "authorization_code",
                "redirect_uri" to REDIRECT_URI,
                "scope" to "r_usr+w_usr+w_sub",
                "code_verifier" to pkce.verifier,
                "client_unique_key" to pkce.uniqueKey,
            )
        )
    }

    /** refresh_token 续期(client_id+secret 与 tidalapi 一致) */
    suspend fun refresh(refreshToken: String): TokenResult? {
        AppLog.log("Tidal", "refresh_token 续期")
        return postToken(
            linkedMapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to clientId,
                "client_secret" to clientSecret,
            )
        )
    }

    private suspend fun postToken(form: Map<String, String>): TokenResult? {
        val resp = Net.postFormRaw(
            TOKEN_URL, form,
            mapOf("Accept" to "application/json"),
        )
        if (resp == null) {
            AppLog.error("Tidal", "oauth2/token 网络失败")
            return null
        }
        AppLog.log("Tidal", "oauth2/token -> HTTP ${resp.status}(${resp.body.length}B)")
        val dict = resp.json
        val access = dict?.xStr("access_token")
        if (resp.status != 200 || dict == null || access == null) {
            // 只记 error 字段名,不记响应体(可能含凭证)
            val err = dict?.xStr("error") ?: "未知"
            AppLog.error("Tidal", "换 token 失败:error=$err")
            return null
        }
        val expiresIn = dict.xInt("expires_in").takeIf { it > 0 } ?: 14400
        val user = dict.optJSONObject("user")
        AppLog.log("Tidal", "换 token 成功,有效期 ${expiresIn}s")
        return TokenResult(
            accessToken = access,
            refreshToken = dict.xStr("refresh_token") ?: "",
            expiresAt = System.currentTimeMillis() / 1000 + expiresIn,
            userId = dict.xStr("user_id") ?: user?.xStr("userId") ?: "",
            countryCode = dict.xStr("countryCode")
                ?: user?.xStr("countryCode") ?: "",
        )
    }
}

/** Tidal 凭证(PKCE 登录才有 refreshToken/expiresAt;手动粘的为空/0) */
data class TidalCredentials(
    val accessToken: String,
    val userId: String = "",
    val countryCode: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0, // unix 秒,0 = 不知道(手动粘的)
) {
    val isValid: Boolean get() = accessToken.isNotEmpty() && countryCode.isNotEmpty()
    val needsRefresh: Boolean
        get() = refreshToken.isNotEmpty() && expiresAt > 0 &&
            System.currentTimeMillis() / 1000 > expiresAt - 120
}

// MARK: - Tidal

object TidalService {

    private const val BASE = "https://api.tidal.com/v1"
    private const val KEY_TOKEN = "tidal_token"
    private const val KEY_USER_ID = "tidal_user_id"
    private const val KEY_COUNTRY = "tidal_country"
    private const val KEY_REFRESH = "tidal_refresh"
    private const val KEY_EXPIRES = "tidal_expires"

    @Volatile private var creds: TidalCredentials? = null
    @Volatile private var pendingPkce: TidalAuth.Pkce? = null
    private val refreshMutex = Mutex()

    /** 启动时调用一次:从加密存储恢复凭证。坏数据一律当没配置,绝不闪退 */
    fun init(context: Context) {
        runCatching {
            val p = ExtraPrefs.init(context)
            val token = p.readString(KEY_TOKEN)
            creds = if (token.isNotEmpty()) {
                TidalCredentials(
                    accessToken = token,
                    userId = p.readString(KEY_USER_ID),
                    countryCode = p.readString(KEY_COUNTRY).ifEmpty { "US" },
                    refreshToken = p.readString(KEY_REFRESH),
                    expiresAt = p.readString(KEY_EXPIRES).toLongOrNull() ?: 0L,
                )
            } else null
        }.onFailure { creds = null }
    }

    val isConfigured: Boolean get() = creds?.isValid == true

    /** 当前凭证状态(设置页显示地区/到期用;别把 token 打进日志/界面) */
    val credentials: TidalCredentials? get() = creds
    val countryCode: String get() = creds?.countryCode ?: ""
    val userId: String get() = creds?.userId ?: ""
    val expiresAt: Long get() = creds?.expiresAt ?: 0L

    private fun save(c: TidalCredentials) {
        creds = c
        ExtraPrefs.get()?.edit()
            ?.putString(KEY_TOKEN, c.accessToken)
            ?.putString(KEY_USER_ID, c.userId)
            ?.putString(KEY_COUNTRY, c.countryCode)
            ?.putString(KEY_REFRESH, c.refreshToken)
            ?.putString(KEY_EXPIRES, if (c.expiresAt > 0) c.expiresAt.toString() else "")
            ?.apply()
    }

    /** 清除凭证(已下载进音乐库的歌不受影响) */
    fun clear() {
        creds = null
        pendingPkce = null
        ExtraPrefs.get()?.edit()
            ?.remove(KEY_TOKEN)?.remove(KEY_USER_ID)?.remove(KEY_COUNTRY)
            ?.remove(KEY_REFRESH)?.remove(KEY_EXPIRES)
            ?.apply()
        AppLog.log("Tidal", "凭证已清除")
    }

    /**
     * 生成 PKCE 登录地址(verifier/challenge/client_unique_key 存内存),
     * WebView 打开它,拦截 redirect 到 tidal.com/android/login/auth
     * 时把 code(或整个 redirect URL)交给 exchangeCode。
     */
    fun authorizeUrl(): String {
        val pkce = TidalAuth.makePkce()
        pendingPkce = pkce
        AppLog.log("Tidal", "生成 PKCE 登录地址")
        return TidalAuth.authorizeUrl(pkce)
    }

    /**
     * 用授权 code 换 token 并保存。传整个 redirect URL 也行,
     * 自动抠 code 参数。成功后顺手 validate 补 userId/地区。
     */
    suspend fun exchangeCode(code: String): Boolean {
        val pkce = pendingPkce
        if (pkce == null) {
            AppLog.error("Tidal", "换 token 失败:没有待用的 PKCE(先调 authorizeUrl)")
            return false
        }
        val realCode = extractCode(code)
        if (realCode.isEmpty()) {
            AppLog.error("Tidal", "换 token 失败:code 为空")
            return false
        }
        val result = TidalAuth.exchange(realCode, pkce) ?: return false
        pendingPkce = null
        var c = TidalCredentials(
            accessToken = result.accessToken,
            userId = result.userId,
            countryCode = result.countryCode,
            refreshToken = result.refreshToken,
            expiresAt = result.expiresAt,
        )
        if (c.countryCode.isEmpty() || c.userId.isEmpty()) {
            validate(c.accessToken)?.let { (uid, country) ->
                c = c.copy(
                    userId = c.userId.ifEmpty { uid },
                    countryCode = c.countryCode.ifEmpty { country },
                )
            }
        }
        if (c.countryCode.isEmpty()) c = c.copy(countryCode = "US")
        save(c)
        AppLog.log("Tidal", "PKCE 登录成功,地区 ${c.countryCode}")
        return true
    }

    private fun extractCode(input: String): String {
        val s = input.trim()
        if (!s.contains("code=")) return s
        val query = s.substringAfter('?', s)
        for (pair in query.split('&')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == "code") {
                return runCatching {
                    java.net.URLDecoder.decode(kv[1], "UTF-8")
                }.getOrDefault(kv[1])
            }
        }
        return ""
    }

    /**
     * 手动粘 token(网页版 token 只能搜、取流是加密 HLS 播不了,
     * 推荐 PKCE 登录)。可直接粘 oauth2/token 的整段 JSON,
     * 自动提取 access_token/user_id/地区;refresh_token 不落盘
     * (粘贴的整段响应只取需要的字段)。保存前 validate 一次。
     */
    suspend fun saveManualInput(input: String): Boolean {
        val s = input.trim()
        if (s.isEmpty()) return false
        var token = s
        var uid = ""
        var country = ""
        if (s.startsWith("{")) {
            val dict = runCatching { JSONObject(s) }.getOrNull() ?: return false
            token = dict.xStr("access_token") ?: return false
            uid = dict.xStr("user_id")
                ?: dict.optJSONObject("user")?.xStr("userId") ?: ""
            country = dict.xStr("countryCode")
                ?: dict.optJSONObject("user")?.xStr("countryCode") ?: ""
        }
        val validated = validate(token) ?: run {
            AppLog.warn("Tidal", "手动 token 校验失败,不保存")
            return false
        }
        save(
            TidalCredentials(
                accessToken = token,
                userId = uid.ifEmpty { validated.first },
                countryCode = country.ifEmpty { validated.second },
            )
        )
        AppLog.log("Tidal", "手动 token 已保存,地区 ${creds?.countryCode}")
        return true
    }

    /** 拿可用凭证:临期/过期且有 refresh 就自动续,失败先用旧的试 */
    internal suspend fun currentCreds(): TidalCredentials? {
        val c = creds ?: return null
        if (!c.needsRefresh) return c
        return refreshMutex.withLock {
            val latest = creds ?: return@withLock null
            if (!latest.needsRefresh) return@withLock latest
            val result = TidalAuth.refresh(latest.refreshToken)
            if (result == null) {
                AppLog.warn("Tidal", "自动续期失败,先用旧 token")
                return@withLock latest
            }
            val renewed = latest.copy(
                accessToken = result.accessToken,
                refreshToken = result.refreshToken.ifEmpty { latest.refreshToken },
                expiresAt = result.expiresAt,
                userId = result.userId.ifEmpty { latest.userId },
                countryCode = result.countryCode.ifEmpty { latest.countryCode },
            )
            save(renewed)
            AppLog.log("Tidal", "自动续期成功")
            renewed
        }
    }

    /** 强制续期一次(自检校验不过时用);成功返回新凭证 */
    internal suspend fun forceRefresh(): TidalCredentials? {
        val c = creds ?: return null
        if (c.refreshToken.isEmpty()) return null
        return refreshMutex.withLock {
            val latest = creds ?: return@withLock null
            if (latest.refreshToken.isEmpty()) return@withLock null
            val result = TidalAuth.refresh(latest.refreshToken)
                ?: return@withLock null
            val renewed = latest.copy(
                accessToken = result.accessToken,
                refreshToken = result.refreshToken.ifEmpty { latest.refreshToken },
                expiresAt = result.expiresAt,
                userId = result.userId.ifEmpty { latest.userId },
                countryCode = result.countryCode.ifEmpty { latest.countryCode },
            )
            save(renewed)
            renewed
        }
    }

    private suspend fun get(
        path: String,
        query: Map<String, String>,
        token: String,
    ): Net.RawResponse? {
        val qs = query.entries.joinToString("&") { "${it.key}=${Net.enc(it.value)}" }
        val url = if (qs.isEmpty()) "$BASE$path" else "$BASE$path?$qs"
        val resp = Net.getRaw(
            url,
            mapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json",
            ),
        )
        if (resp == null) {
            AppLog.error("Tidal", "GET $path 网络失败")
        } else {
            AppLog.log("Tidal", "GET $path -> HTTP ${resp.status}(${resp.body.length}B)")
        }
        return resp
    }

    /** 校验 token:GET /v1/sessions 拿 (userId, countryCode),无效/网络失败 null */
    suspend fun validate(token: String): Pair<String, String>? {
        val resp = get("/sessions", emptyMap(), token) ?: return null
        if (resp.status != 200) return null
        val dict = resp.json ?: return null
        val country = dict.xStr("countryCode") ?: return null
        return (dict.xStr("userId") ?: "") to country
    }

    /** 测试连接,返回可直接展示的中文结果 */
    suspend fun testConnection(): String {
        val c = currentCreds()
        if (c == null || !c.isValid) return "还没登录 Tidal"
        val result = validate(c.accessToken)
            ?: return "连接失败:token 可能已过期,请重新登录"
        // 顺手把地区/userId 校准落盘
        if (result.second != c.countryCode || result.first.isNotEmpty()) {
            save(
                c.copy(
                    userId = result.first.ifEmpty { c.userId },
                    countryCode = result.second,
                )
            )
        }
        val expiry = if (c.expiresAt > 0) {
            val remain = c.expiresAt - System.currentTimeMillis() / 1000
            if (remain > 0) {
                ",token 还剩约 ${maxOf(remain / 60, 1)} 分钟" +
                    if (c.refreshToken.isNotEmpty()) ",会自动续" else ""
            } else ""
        } else ""
        return "连接成功,地区 ${result.second}$expiry"
    }

    // MARK: 解析

    /** Tidal 图片字段是 uuid,横杠换斜杠拼 CDN;歌单封面优先 squareImage(方图) */
    private fun coverUrl(uuid: String?, size: Int = 640): String? {
        var value = uuid?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (!value.contains("/")) value = value.replace("-", "/")
        return "https://resources.tidal.com/images/$value/${size}x$size.jpg"
    }

    private fun playlistCoverUrl(dict: JSONObject): String? {
        val nested = dict.optJSONObject("images")
        return coverUrl(
            dict.xStr("squareImage")
                ?: nested?.xStr("squareImage")
                ?: dict.xStr("imageId")
                ?: dict.xStr("customImageUrl")
                ?: dict.xStr("image")
                ?: nested?.xStr("image")
        )
    }

    private fun parseTrack(item: JSONObject): Track? {
        val id = item.xStr("id") ?: return null
        val title = item.xStr("title") ?: return null
        val artistObj = item.optJSONObject("artist")
            ?: item.optJSONArray("artists")?.optJSONObject(0)
        val album = item.optJSONObject("album")
        val tags = item.optJSONObject("mediaMetadata")
            ?.optJSONArray("tags")?.xStrings() ?: emptyList()
        val quality = when {
            tags.contains("HIRES_LOSSLESS") -> "Hi-Res FLAC"
            item.xStr("audioQuality") == "LOSSLESS" -> "FLAC"
            else -> "AAC"
        }
        val isFlac = quality.contains("FLAC")
        return Track(
            title = title,
            artist = artistObj?.xStr("name") ?: "",
            album = album?.xStr("title") ?: "未知专辑",
            durationSec = item.xInt("duration"),
            source = Source.TIDAL,
            sourceId = id,
            coverUrl = coverUrl(album?.xStr("cover"), 320),
            quality = quality,
            formatInfo = AudioFormatInfo(
                format = if (isFlac) "FLAC" else "AAC",
                sampleRateHz = if (quality.contains("Hi-Res")) 96_000 else 44_100,
                bitDepth = if (isFlac) 24 else 0,
                bitrateKbps = if (isFlac) 0 else 320,
            ),
            artistId = artistObj?.xStr("id") ?: "",
            albumId = album?.xStr("id") ?: "",
        )
    }

    private fun parseArtist(item: JSONObject): ArtistItem? {
        val id = item.xStr("id") ?: return null
        val name = item.xStr("name") ?: return null
        return ArtistItem(
            id = id, name = name,
            coverUrl = coverUrl(item.xStr("picture"), 320),
            source = Source.TIDAL,
        )
    }

    private fun parseAlbum(item: JSONObject): AlbumItem? {
        val id = item.xStr("id") ?: return null
        val title = item.xStr("title") ?: return null
        val artist = item.optJSONObject("artist")?.xStr("name")
            ?: item.optJSONArray("artists")?.optJSONObject(0)?.xStr("name") ?: ""
        return AlbumItem(
            id = id, title = title, artist = artist,
            coverUrl = coverUrl(item.xStr("cover"), 750),
            source = Source.TIDAL,
            year = item.xStr("releaseDate")?.take(4) ?: "",
        )
    }

    /** 递归收集响应里的歌单对象(uuid/title/numberOfTracks/image),promotions 与 pages/home 形状不一 */
    private fun collectPlaylists(
        value: Any?,
        into: MutableList<PlaylistItem>,
        seen: MutableSet<String>,
    ) {
        when (value) {
            is JSONObject -> {
                val uuid = value.xStr("uuid")
                val title = value.xStr("title")
                if (uuid != null && title != null && seen.add(uuid)) {
                    into += PlaylistItem(
                        id = uuid, title = title,
                        coverUrl = playlistCoverUrl(value),
                        source = Source.TIDAL,
                        trackCount = value.xInt("numberOfTracks"),
                    )
                }
                // promotions 形状:type=PLAYLIST + artifactId/header
                if (value.xStr("type") == "PLAYLIST") {
                    val artifactId = value.xStr("artifactId")
                    val header = value.xStr("header")
                    if (artifactId != null && header != null && seen.add(artifactId)) {
                        into += PlaylistItem(
                            id = artifactId, title = header,
                            coverUrl = playlistCoverUrl(value),
                            source = Source.TIDAL,
                        )
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    collectPlaylists(value.opt(keys.next()), into, seen)
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    collectPlaylists(value.opt(i), into, seen)
                }
            }
        }
    }

    private fun collectAlbums(
        value: Any?,
        into: MutableList<AlbumItem>,
        seen: MutableSet<String>,
    ) {
        when (value) {
            is JSONObject -> {
                if (value.xStr("uuid") == null &&
                    (value.has("cover") || value.has("releaseDate"))
                ) {
                    parseAlbum(value)?.let {
                        if (seen.add(it.id)) into += it
                    }
                }
                if (value.xStr("type") == "ALBUM") {
                    val artifactId = value.xStr("artifactId")
                    val header = value.xStr("header")
                    if (artifactId != null && header != null && seen.add(artifactId)) {
                        into += AlbumItem(
                            id = artifactId, title = header, artist = "",
                            coverUrl = playlistCoverUrl(value),
                            source = Source.TIDAL,
                        )
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    collectAlbums(value.opt(keys.next()), into, seen)
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    collectAlbums(value.opt(i), into, seen)
                }
            }
        }
    }

    private fun collectArtists(
        value: Any?,
        into: MutableList<ArtistItem>,
        seen: MutableSet<String>,
    ) {
        when (value) {
            is JSONObject -> {
                if (value.has("picture")) {
                    parseArtist(value)?.let {
                        if (seen.add(it.id)) into += it
                    }
                }
                if (value.xStr("type") == "ARTIST") {
                    val artifactId = value.xStr("artifactId")
                    val header = value.xStr("header")
                    if (artifactId != null && header != null && seen.add(artifactId)) {
                        into += ArtistItem(
                            id = artifactId, name = header,
                            coverUrl = playlistCoverUrl(value),
                            source = Source.TIDAL,
                        )
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    collectArtists(value.opt(keys.next()), into, seen)
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    collectArtists(value.opt(i), into, seen)
                }
            }
        }
    }

    // MARK: 搜索 / 歌词

    suspend fun search(query: String): List<Track> {
        val c = currentCreds()
        if (c == null || !c.isValid) {
            AppLog.warn("Tidal", "搜索跳过:没登录")
            return emptyList()
        }
        AppLog.log("Tidal", "搜索「$query」地区 ${c.countryCode}")
        val resp = get(
            "/search/tracks",
            mapOf(
                "query" to query, "countryCode" to c.countryCode,
                "limit" to "20", "offset" to "0",
            ),
            c.accessToken,
        ) ?: return emptyList()
        if (resp.status != 200) return emptyList()
        val items = resp.json?.optJSONArray("items")?.xObjects() ?: return emptyList()
        val tracks = items.mapNotNull { parseTrack(it) }
        AppLog.log("Tidal", "搜索返回 ${tracks.size} 首")
        return tracks
    }

    suspend fun searchArtists(query: String): List<ArtistItem> {
        val items = searchItems("/search/artists", query)
        val artists = items.mapNotNull { parseArtist(it) }
        AppLog.log("Tidal", "搜歌手「$query」返回 ${artists.size} 位")
        return artists
    }

    private suspend fun searchItems(
        path: String,
        query: String,
        limit: Int = 20,
    ): List<JSONObject> {
        val c = currentCreds()
        if (c == null || !c.isValid) return emptyList()
        val resp = get(
            path,
            mapOf(
                "query" to query, "countryCode" to c.countryCode,
                "limit" to limit.toString(), "offset" to "0",
            ),
            c.accessToken,
        ) ?: return emptyList()
        if (resp.status != 200) return emptyList()
        return resp.json?.optJSONArray("items")?.xObjects() ?: emptyList()
    }

    /** 歌词:subtitles 是同步 LRC,lyrics 是纯文本;没歌词静默 null */
    suspend fun lyrics(track: Track): String? {
        val c = currentCreds()
        if (c == null || !c.isValid || track.sourceId.isEmpty()) return null
        val resp = get(
            "/tracks/${track.sourceId}/lyrics",
            mapOf(
                "countryCode" to c.countryCode,
                "locale" to "en_US", "deviceType" to "BROWSER",
            ),
            c.accessToken,
        )
        if (resp == null || resp.status != 200) {
            AppLog.log("歌词", "Tidal 没拿到(或这首没歌词)")
            return null
        }
        val dict = resp.json ?: return null
        val subtitles = dict.xStr("subtitles")
        if (subtitles != null && subtitles.contains("[")) return subtitles
        return dict.xStr("lyrics")
    }

    // MARK: 发现页官方歌单(没登录返回空,板块不显示)

    private suspend fun promotionDicts(): List<JSONObject> {
        val c = currentCreds()
        if (c == null || !c.isValid) return emptyList()
        val dicts = mutableListOf<JSONObject>()
        for ((path, query) in listOf(
            "/promotions" to mapOf(
                "countryCode" to c.countryCode, "limit" to "50", "offset" to "0",
            ),
            "/pages/home" to mapOf(
                "countryCode" to c.countryCode,
                "locale" to "en_US", "deviceType" to "BROWSER",
            ),
        )) {
            val resp = get(path, query, c.accessToken) ?: continue
            if (resp.status == 200) resp.json?.let { dicts += it }
        }
        return dicts
    }

    /** 官方推荐歌单:先 promotions,没捞到再试 pages/home */
    suspend fun featuredPlaylists(): List<PlaylistItem> {
        val c = currentCreds()
        if (c == null || !c.isValid) {
            AppLog.log("Tidal", "发现歌单跳过:没登录")
            return emptyList()
        }
        for ((path, query) in listOf(
            "/promotions" to mapOf(
                "countryCode" to c.countryCode, "limit" to "50", "offset" to "0",
            ),
            "/pages/home" to mapOf(
                "countryCode" to c.countryCode,
                "locale" to "en_US", "deviceType" to "BROWSER",
            ),
        )) {
            val resp = get(path, query, c.accessToken)
            if (resp == null || resp.status != 200 || resp.json == null) {
                AppLog.warn("Tidal", "发现歌单 $path 失败")
                continue
            }
            val playlists = mutableListOf<PlaylistItem>()
            collectPlaylists(resp.json, playlists, mutableSetOf())
            val withCover = playlists.count { it.coverUrl != null }
            AppLog.log("Tidal", "发现歌单 $path 捞到 ${playlists.size} 张,有封面 $withCover 张")
            if (playlists.isNotEmpty()) return playlists.take(20)
        }
        return emptyList()
    }

    /** 中文歌单:按华语关键词搜 /search/playlists,筛掉无关英文单,中文标题排前面 */
    suspend fun chinesePlaylists(): List<PlaylistItem> {
        val c = currentCreds()
        if (c == null || !c.isValid) {
            AppLog.log("Tidal", "中文歌单跳过:没登录")
            return emptyList()
        }
        val batches = coroutineScope {
            ChinesePlaylist.keywords.map { keyword ->
                async {
                    val resp = get(
                        "/search/playlists",
                        mapOf(
                            "query" to keyword, "countryCode" to c.countryCode,
                            "limit" to "20", "offset" to "0",
                        ),
                        c.accessToken,
                    )
                    if (resp == null || resp.status != 200 || resp.json == null) {
                        emptyList<PlaylistItem>()
                    } else {
                        val playlists = mutableListOf<PlaylistItem>()
                        collectPlaylists(resp.json, playlists, mutableSetOf())
                        playlists
                    }
                }
            }.awaitAll()
        }
        val seen = mutableSetOf<String>()
        val merged = batches.flatten().filter {
            seen.add(it.id) && ChinesePlaylist.matches(it.title)
        }
        val sorted = merged.withIndex()
            .sortedWith(
                compareBy(
                    { ChinesePlaylist.score(it.value.title) },
                    { it.index },
                )
            )
            .map { it.value }
        AppLog.log("Tidal", "中文歌单搜到 ${sorted.size} 张")
        return sorted.take(20)
    }

    /** 官方歌单曲目:playlists/{id}/items,items[].item 是曲目 */
    suspend fun playlistTracks(id: String): List<Track> {
        val c = currentCreds()
        if (c == null || !c.isValid) return emptyList()
        for (path in listOf("/playlists/$id/items", "/playlists/$id/tracks")) {
            val resp = get(
                path,
                mapOf(
                    "countryCode" to c.countryCode,
                    "limit" to "100", "offset" to "0",
                ),
                c.accessToken,
            ) ?: continue
            if (resp.status != 200) continue
            val items = resp.json?.optJSONArray("items")?.xObjects() ?: continue
            val tracks = items.mapNotNull { entry ->
                parseTrack(entry.optJSONObject("item") ?: entry)
            }
            AppLog.log("Tidal", "歌单曲目 $path 返回 ${tracks.size} 首")
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    // MARK: 歌手页 / 专辑栏 / 歌手栏

    private suspend fun resolveArtistId(artistId: String, name: String): String? {
        if (artistId.isNotEmpty()) return artistId
        if (name.isBlank()) return null
        val best = searchArtists(name).maxByOrNull { nameScore(it.name, name) }
            ?: return null
        return if (nameScore(best.name, name) >= 2) best.id else null
    }

    /** 歌手热门歌曲:artists/{id}/toptracks,拿不到退回搜歌筛歌手 */
    suspend fun artistTopTracks(artistId: String, name: String): List<Track> {
        val id = resolveArtistId(artistId, name)
        val c = currentCreds()
        if (id != null && c != null && c.isValid) {
            val resp = get(
                "/artists/$id/toptracks",
                mapOf(
                    "countryCode" to c.countryCode,
                    "limit" to "20", "offset" to "0",
                ),
                c.accessToken,
            )
            if (resp != null && resp.status == 200) {
                val items = resp.json?.optJSONArray("items")?.xObjects()
                val tracks = items?.mapNotNull { parseTrack(it) } ?: emptyList()
                if (tracks.isNotEmpty()) {
                    AppLog.log("Tidal", "歌手「$name」热门歌曲 ${tracks.size} 首")
                    return tracks
                }
            }
        }
        return search(name).filter { nameScore(it.artist, name) >= 2 }.take(20)
    }

    /** 歌手专辑:artists/{id}/albums,拿不到退回搜专辑筛歌手 */
    suspend fun artistAlbums(artistId: String, name: String): List<AlbumItem> {
        val id = resolveArtistId(artistId, name)
        val c = currentCreds()
        if (id != null && c != null && c.isValid) {
            val resp = get(
                "/artists/$id/albums",
                mapOf(
                    "countryCode" to c.countryCode,
                    "limit" to "50", "offset" to "0",
                ),
                c.accessToken,
            )
            if (resp != null && resp.status == 200) {
                val items = resp.json?.optJSONArray("items")?.xObjects()
                val albums = items?.mapNotNull { parseAlbum(it) } ?: emptyList()
                if (albums.isNotEmpty()) {
                    AppLog.log("Tidal", "歌手「$name」专辑 ${albums.size} 张")
                    return albums
                }
            }
        }
        return searchItems("/search/albums", name)
            .mapNotNull { parseAlbum(it) }
            .filter { nameScore(it.artist, name) >= 2 }
            .take(20)
    }

    /** 专辑曲目 albums/{id}/items */
    suspend fun albumTracks(id: String): List<Track> {
        val c = currentCreds()
        if (c == null || !c.isValid) return emptyList()
        for (path in listOf("/albums/$id/items", "/albums/$id/tracks")) {
            val resp = get(
                path,
                mapOf(
                    "countryCode" to c.countryCode,
                    "limit" to "100", "offset" to "0",
                ),
                c.accessToken,
            ) ?: continue
            if (resp.status != 200) continue
            val items = resp.json?.optJSONArray("items")?.xObjects() ?: continue
            val tracks = items.mapNotNull { entry ->
                parseTrack(entry.optJSONObject("item") ?: entry)
            }
            if (tracks.isNotEmpty()) {
                AppLog.log("Tidal", "专辑曲目返回 ${tracks.size} 首")
                return tracks
            }
        }
        return emptyList()
    }

    /** 相关歌单:按歌手名搜歌单,标题带歌手名的排前面 */
    suspend fun relatedPlaylists(name: String): List<PlaylistItem> {
        val items = searchItems("/search/playlists", name)
        val playlists = mutableListOf<PlaylistItem>()
        val seen = mutableSetOf<String>()
        for (item in items) collectPlaylists(item, playlists, seen)
        val scored = playlists.map { it to nameScore(it.title, name) }
        val related = scored.filter { it.second >= 1 }
        val pool = if (related.isEmpty()) scored else related
        val sorted = pool.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<Pair<PlaylistItem, Int>>> {
                    it.value.second
                }.thenBy { it.index }
            )
            .map { it.value.first }
        AppLog.log("Tidal", "歌手「$name」相关歌单 ${sorted.size} 张")
        return sorted.take(20)
    }

    /** 推荐专辑:官方 promotions/home 捞专辑;捞不到用官方歌单曲目的专辑去重兜底 */
    suspend fun recommendedAlbums(): List<AlbumItem> {
        val albums = mutableListOf<AlbumItem>()
        val seen = mutableSetOf<String>()
        for (dict in promotionDicts()) {
            collectAlbums(dict, albums, seen)
            if (albums.size >= 20) break
        }
        if (albums.isEmpty()) {
            outer@ for (playlist in featuredPlaylists().take(3)) {
                for (track in playlistTracks(playlist.id)) {
                    if (track.albumId.isEmpty() || !seen.add(track.albumId)) continue
                    albums += AlbumItem(
                        id = track.albumId,
                        title = track.displayAlbum,
                        artist = track.displayArtist,
                        coverUrl = track.coverUrl,
                        source = Source.TIDAL,
                    )
                    if (albums.size >= 20) break@outer
                }
            }
        }
        AppLog.log("Tidal", "推荐专辑 ${albums.size} 张")
        return albums.take(20)
    }

    /** 热门歌手:官方 promotions/home 捞歌手;捞不到用官方歌单曲目的歌手去重兜底 */
    suspend fun hotArtists(): List<ArtistItem> {
        val artists = mutableListOf<ArtistItem>()
        val seen = mutableSetOf<String>()
        for (dict in promotionDicts()) {
            collectArtists(dict, artists, seen)
            if (artists.size >= 20) break
        }
        if (artists.isEmpty()) {
            outer@ for (playlist in featuredPlaylists().take(3)) {
                for (track in playlistTracks(playlist.id)) {
                    val key = track.artistId.ifEmpty { NameMatch.norm(track.displayArtist) }
                    if (key.isEmpty() || !seen.add(key)) continue
                    artists += ArtistItem(
                        id = track.artistId.ifEmpty { key },
                        name = track.displayArtist,
                        coverUrl = track.coverUrl,
                        source = Source.TIDAL,
                    )
                    if (artists.size >= 20) break@outer
                }
            }
        }
        AppLog.log("Tidal", "热门歌手 ${artists.size} 位")
        return artists.take(20)
    }

    // MARK: 取流

    /** 从 MPD 抠格式信息:bandwidth/codecs/audioSamplingRate,Representation id 形如 "FLAC,44100,16" */
    private fun dashFormatInfo(
        mpd: String,
        quality: String,
        durationSec: Int,
    ): AudioFormatInfo {
        var format = if (quality == "HIGH") "AAC" else "FLAC"
        var sampleRate = if (quality == "HI_RES_LOSSLESS") 96_000 else 44_100
        var bitDepth = when (quality) {
            "HIGH" -> 0
            "HI_RES_LOSSLESS" -> 24
            else -> 16
        }
        var bitrate = if (quality == "HIGH") 320 else 0
        var sizeBytes = 0L

        fun attr(name: String): String? {
            val start = mpd.indexOf("$name=\"")
            if (start < 0) return null
            val rest = mpd.substring(start + name.length + 2)
            val end = rest.indexOf('"')
            return if (end < 0) null else rest.substring(0, end)
        }

        attr("bandwidth")?.toLongOrNull()?.takeIf { it > 0 }?.let { bandwidth ->
            bitrate = (bandwidth / 1000).toInt()
            if (durationSec > 0) sizeBytes = bandwidth * durationSec / 8
        }
        attr("audioSamplingRate")?.toIntOrNull()?.takeIf { it > 0 }?.let {
            sampleRate = it
        }
        attr("codecs")?.lowercase()?.let { codecs ->
            if (codecs.contains("flac")) format = "FLAC"
            else if (codecs.contains("mp4a")) format = "AAC"
        }
        attr("id")?.takeIf { it.contains(",") }?.let { repId ->
            val parts = repId.split(",")
            if (parts.size >= 3) {
                parts[1].toIntOrNull()?.let { sampleRate = it }
                parts[2].toIntOrNull()?.let { bitDepth = it }
            }
        }
        return AudioFormatInfo(
            format = format, sampleRateHz = sampleRate,
            bitDepth = bitDepth, bitrateKbps = bitrate, sizeBytes = sizeBytes,
        )
    }

    /**
     * 播放/下载地址:LOSSLESS 优先,HI_RES_LOSSLESS 次之,HIGH 兜底
     * (同 iOS:LOSSLESS 的 DASH 是原生 FLAC 分片,Hi-Res 次之)。
     * 只给试听片段(assetPresentation != FULL)的档位拒绝、降档;
     * 三档全拿不到返回 null,上层换源。
     */
    suspend fun streamPlan(track: Track): StreamPlan? {
        val c = currentCreds()
        if (c == null || !c.isValid || track.sourceId.isEmpty()) {
            AppLog.warn("Tidal", "取流跳过:没登录或曲目缺 id")
            return null
        }
        AppLog.log("Tidal", "取流「${track.title}」id=${track.sourceId} 地区 ${c.countryCode}")
        for (quality in listOf("LOSSLESS", "HI_RES_LOSSLESS", "HIGH")) {
            AppLog.log("Tidal", "请求档位 $quality")
            val resp = get(
                "/tracks/${track.sourceId}/playbackinfopostpaywall",
                mapOf(
                    "countryCode" to c.countryCode,
                    "audioquality" to quality,
                    "playbackmode" to "STREAM",
                    "assetpresentation" to "FULL",
                ),
                c.accessToken,
            )
            if (resp == null) {
                AppLog.warn("Tidal", "档位 $quality 无响应,降档")
                continue
            }
            val dict = resp.json
            if (resp.status != 200 || dict == null) {
                AppLog.warn("Tidal", "档位 $quality HTTP ${resp.status} 或返回非 JSON,降档")
                continue
            }
            val presentation = dict.xStr("assetPresentation")
            if (presentation != null && presentation != "FULL") {
                AppLog.warn("Tidal", "档位 $quality 只给试听($presentation),降档")
                continue
            }
            val manifestB64 = dict.xStr("manifest")
            val manifestData = manifestB64?.let {
                runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
            }
            if (manifestData == null) {
                AppLog.warn("Tidal", "档位 $quality 返回里没有 manifest,降档")
                continue
            }
            val mime = (dict.xStr("manifestMimeType") ?: "").lowercase()
            AppLog.log(
                "Tidal",
                "档位 $quality manifestMimeType=${mime.ifEmpty { "(空)" }}",
            )
            // DASH 分段清单(PKCE 登录实机三档都是这个):MPD 原文带走
            if (mime.contains("dash")) {
                val mpd = String(manifestData, Charsets.UTF_8)
                AppLog.log("Tidal", "取流成功 $quality kind=DASH ext=m4a MPD=${manifestData.size}B")
                return StreamPlan(
                    kind = StreamPlan.Kind.DASH,
                    manifest = mpd,
                    ext = "m4a",
                    formatInfo = dashFormatInfo(mpd, quality, track.durationSec),
                    trackId = track.sourceId,
                )
            }
            val manifest = runCatching {
                JSONObject(String(manifestData, Charsets.UTF_8))
            }.getOrNull()
            val urls = manifest?.optJSONArray("urls")?.xStrings() ?: emptyList()
            val first = urls.firstOrNull()
            if (!(mime.contains("bts") || mime.contains("emu")) ||
                manifest == null || first == null || !first.startsWith("http")
            ) {
                AppLog.warn("Tidal", "档位 $quality manifest 不是 BTS/EMU(mime=$mime),降档")
                continue
            }
            val codec = (manifest.xStr("codecs") ?: "").lowercase()
            val manifestMime = (manifest.xStr("mimeType") ?: "").lowercase()
            AppLog.log(
                "Tidal",
                "档位 $quality manifest codec=${codec.ifEmpty { "(空)" }} " +
                    "mimeType=${manifestMime.ifEmpty { "(空)" }} urls=${urls.size}",
            )
            // EMU/HLS:内层 mimeType 是 mpegurl,或地址本身是 .m3u8。
            // m3u8 不是音频文件,绝不能当直链下载;标 HLS。
            // (网页 token 的 EMU 是 SAMPLE-AES 加密,播不了是账号问题,
            //  这里照实返回,上层失败换源;PKCE 登录不会走到这条)
            val isHls = manifestMime.contains("mpegurl") ||
                first.substringBefore('?').lowercase().endsWith(".m3u8")
            // EMU 的 codecs 常为空,按档位判 FLAC
            val isFlac = codec.contains("flac") || manifestMime.contains("flac") ||
                quality == "LOSSLESS" || quality == "HI_RES_LOSSLESS"
            // HLS 拼出来是 fMP4 容器落 .m4a;FLAC-in-MP4 直链安卓
            // ExoPlayer 能解(不像 iOS AVPlayer 要降档),容器是 MP4 落 .m4a
            val ext = when {
                isHls -> "m4a"
                isFlac && manifestMime.contains("mp4") -> "m4a"
                isFlac -> "flac"
                else -> "m4a"
            }
            val bitrate = if (isFlac) 0 else 320
            val sizeBytes = if (bitrate > 0 && track.durationSec > 0) {
                bitrate.toLong() * 1000 * track.durationSec / 8
            } else 0L
            AppLog.log(
                "Tidal",
                "取流成功 $quality kind=${if (isHls) "HLS" else "直链"} " +
                    "ext=$ext ${AppLog.url(first)}",
            )
            return StreamPlan(
                kind = if (isHls) StreamPlan.Kind.HLS else StreamPlan.Kind.DIRECT,
                url = first,
                ext = ext,
                formatInfo = AudioFormatInfo(
                    format = if (isFlac) "FLAC" else "AAC",
                    sampleRateHz = if (quality == "HI_RES_LOSSLESS") 96_000 else 44_100,
                    bitDepth = if (isFlac) {
                        if (quality == "HI_RES_LOSSLESS") 24 else 16
                    } else 0,
                    bitrateKbps = bitrate,
                    sizeBytes = sizeBytes,
                ),
                trackId = track.sourceId,
            )
        }
        AppLog.error("Tidal", "三档全拿不到播放地址(token 过期/没会员/地区限制?)")
        return null
    }
}

// MARK: - Deezer

private class DeezerException(message: String) : Exception(message)

/**
 * gw-light 会话缓存:sid + checkForm(api_token)+ license_token
 * + 无损权限。checkForm 绑定 deezer.ping 发的 sid 会话:
 * 不先 ping 拿 sid、后续请求不带 sid cookie,网关就以
 * CSRF/VALID_TOKEN_REQUIRED 拒掉带 api_token 的调用
 * (iOS 实机:getUserData 成功,song.getData 返回 gw error)。
 * deemix/streamrip 都是 ping -> getUserData -> 带 arl+sid 两 cookie 调 gw。
 */
private object DeezerSession {
    @Volatile private var sid: String? = null
    @Volatile private var checkForm: String? = null
    @Volatile private var licenseToken: String? = null
    @Volatile private var canLossless = false
    @Volatile private var userId: String? = null
    private val mutex = Mutex()

    data class Info(
        val sid: String,
        val checkForm: String,
        val licenseToken: String,
        val canLossless: Boolean,
        val userId: String,
    )

    fun reset() {
        sid = null
        checkForm = null
        licenseToken = null
        canLossless = false
        userId = null
    }

    private fun cached(): Info? {
        val s = sid; val f = checkForm; val l = licenseToken; val u = userId
        return if (s != null && f != null && l != null && u != null) {
            Info(s, f, l, canLossless, u)
        } else null
    }

    /** 抛错带步骤名:界面能显示卡在哪一步,不再所有失败都吞成 null */
    suspend fun info(arl: String): Info {
        cached()?.let {
            AppLog.log("Deezer", "会话缓存命中,无损权限=${if (it.canLossless) "有" else "无"}")
            return it
        }
        return mutex.withLock {
            cached()?.let { return@withLock it }
            // 先 ping 开会话拿 sid,checkForm 绑这个 sid
            val newSid = DeezerService.ping(arl)
            val dict = DeezerService.gwLight(
                method = "deezer.getUserData", apiToken = "", arl = arl,
                sid = newSid, body = JSONObject(),
                step = "Deezer 登录校验(getUserData)",
            )
            val results = dict.optJSONObject("results")
            val form = results?.xStr("checkForm")
            val user = results?.optJSONObject("USER")
            if (results == null || form == null || user == null) {
                AppLog.error("Deezer", "getUserData 返回里没有 checkForm/USER")
                throw DeezerException("Deezer 登录校验失败:返回里没有 checkForm,ARL 可能不对")
            }
            val uid = user.xStr("USER_ID") ?: "0"
            if (uid == "0") {
                AppLog.error("Deezer", "getUserData USER_ID=0,ARL 无效或过期")
                throw DeezerException("Deezer ARL 无效或过期,重新填一下")
            }
            val options = user.optJSONObject("OPTIONS")
            val license = options?.xStr("license_token")
            if (options == null || license == null) {
                AppLog.error("Deezer", "getUserData 没有 license_token(可能不是 Premium)")
                throw DeezerException("Deezer 登录校验失败:账号没有 license_token(可能不是 Premium)")
            }
            val quality = options.optJSONObject("web_sound_quality")
            val lossless = (quality?.xBool("lossless") == true) ||
                options.xBool("web_lossless")
            sid = newSid
            checkForm = form
            licenseToken = license
            canLossless = lossless
            userId = uid
            AppLog.log("Deezer", "登录校验成功,无损权限=${if (lossless) "有" else "无"}")
            Info(newSid, form, license, lossless, uid)
        }
    }
}

object DeezerService {

    private const val KEY_ARL = "deezer_arl"
    private const val GW_URL = "https://www.deezer.com/ajax/gw-light.php"
    private const val PUBLIC_BASE = "https://api.deezer.com"

    @Volatile private var arl: String? = null

    /** 启动时调用一次:从加密存储恢复 ARL。坏数据当没配置,绝不闪退 */
    fun init(context: Context) {
        runCatching {
            val p = ExtraPrefs.init(context)
            arl = p.readString(KEY_ARL).takeIf { it.isNotEmpty() }
        }.onFailure { arl = null }
    }

    val isConfigured: Boolean get() = !arl.isNullOrEmpty()

    /** 保存 ARL(从 deezer.com 登录后 Cookie 里抠的 arl 值);会话缓存作废重建 */
    fun saveArl(value: String) {
        val trimmed = value.trim()
        arl = trimmed.takeIf { it.isNotEmpty() }
        ExtraPrefs.get()?.edit()?.putString(KEY_ARL, trimmed)?.apply()
        DeezerSession.reset()
        AppLog.log("Deezer", if (trimmed.isEmpty()) "ARL 已清空" else "ARL 已保存")
    }

    fun clear() {
        arl = null
        ExtraPrefs.get()?.edit()?.remove(KEY_ARL)?.apply()
        DeezerSession.reset()
        AppLog.log("Deezer", "凭证已清除")
    }

    /** 测试连接:强制重建会话校验 ARL,返回可直接展示的中文结果 */
    suspend fun testConnection(): String {
        val current = arl
        if (current.isNullOrEmpty()) return "还没填 Deezer ARL"
        return try {
            DeezerSession.reset()
            val info = DeezerSession.info(current)
            "连接成功,无损权限=${if (info.canLossless) "有" else "无"}"
        } catch (e: DeezerException) {
            e.message ?: "连接失败"
        } catch (e: Exception) {
            "连接失败:${e.message ?: "网络错误"}"
        }
    }

    /** 校验 ARL 是否有效(自检用,强制重建会话) */
    internal suspend fun validate(): Boolean {
        val current = arl ?: return false
        return try {
            DeezerSession.reset()
            DeezerSession.info(current)
            true
        } catch (e: Exception) {
            AppLog.warn("Deezer", "ARL 校验失败:${e.message}")
            false
        }
    }

    // MARK: gw-light

    /** 开会话:GET deezer.ping 拿 SESSION(sid),后续 gw 请求必须带 sid cookie */
    internal suspend fun ping(arl: String): String {
        val url = "$GW_URL?method=deezer.ping&input=3&api_version=1.0&api_token="
        AppLog.log("Deezer", "ping 开会话(deezer.ping)")
        val resp = Net.getRaw(
            url,
            mapOf(
                "Cookie" to "arl=$arl",
                "Referer" to "https://www.deezer.com/",
            ),
        ) ?: throw DeezerException("Deezer 登录校验失败:ping 网络失败")
        val sid = resp.json?.optJSONObject("results")?.xStr("SESSION")
        if (sid.isNullOrEmpty()) {
            AppLog.error("Deezer", "ping 返回里没有 SESSION(${resp.body.length}B)")
            throw DeezerException("Deezer 登录校验失败:ping 没拿到会话")
        }
        AppLog.log("Deezer", "ping 成功,已拿 sid")
        return sid
    }

    /** gw error 具体内容(脱敏:只留错误键名与短消息,长串截断) */
    private fun gwErrorText(gwError: Any?): String {
        fun clean(text: String): String {
            val trimmed = text.trim()
            return if (trimmed.length > 80) trimmed.take(80) + "…" else trimmed
        }
        return when (gwError) {
            is JSONObject -> {
                val keys = mutableListOf<String>()
                val it = gwError.keys()
                while (it.hasNext()) keys += it.next()
                keys.sorted().joinToString("; ") { key ->
                    when (val value = gwError.opt(key)) {
                        is String -> "$key: ${clean(value)}"
                        is JSONObject -> {
                            val message = value.xStr("message")
                                ?: value.xStr("code") ?: ""
                            if (message.isEmpty()) key else "$key: ${clean(message)}"
                        }
                        else -> key
                    }
                }
            }
            is JSONArray -> (0 until gwError.length())
                .mapNotNull { gwError.optString(it).takeIf { s -> s.isNotEmpty() } }
                .joinToString("; ") { clean(it) }
            is String -> clean(gwError)
            else -> "未知 gw error"
        }
    }

    /** 带会话的 gw 调用:失败先刷新会话(ping+getUserData)重试一次——checkForm 过期就是这么表现的 */
    private suspend fun gwAuthed(
        method: String,
        arl: String,
        body: JSONObject,
        step: String,
    ): JSONObject {
        val session = DeezerSession.info(arl)
        return try {
            gwLight(method, session.checkForm, arl, session.sid, body, step)
        } catch (e: DeezerException) {
            AppLog.warn("Deezer", "$step 失败,刷新会话重试一次")
            DeezerSession.reset()
            val fresh = DeezerSession.info(arl)
            gwLight(method, fresh.checkForm, arl, fresh.sid, body, step)
        }
    }

    /**
     * gw-light 调用:POST,arl+sid 两 cookie,body 是 JSON
     * (Content-Type 按网页播放器用 text/plain)。
     * 网络/HTTP/gw error 都抛带步骤名的错,gw error 记日志(脱敏)。
     */
    internal suspend fun gwLight(
        method: String,
        apiToken: String,
        arl: String,
        sid: String,
        body: JSONObject,
        step: String,
    ): JSONObject {
        val cid = System.currentTimeMillis() % 1_000_000_000
        val url = "$GW_URL?method=${Net.enc(method)}&input=3&api_version=1.0" +
            "&api_token=${Net.enc(apiToken)}&cid=$cid"
        AppLog.log("Deezer", "$step 请求 method=$method")
        val resp = Net.postRaw(
            url, body.toString(), "text/plain;charset=UTF-8",
            mapOf(
                "Cookie" to "arl=$arl; sid=$sid",
                "Referer" to "https://www.deezer.com/",
            ),
        ) ?: throw DeezerException("$step 网络失败,检查网络/代理")
        AppLog.log("Deezer", "$step -> HTTP ${resp.status}(${resp.body.length}B)")
        if (resp.status != 200) {
            throw DeezerException("$step 失败:HTTP ${resp.status}")
        }
        val dict = resp.json
            ?: throw DeezerException("$step 失败:返回不是 JSON")
        // gw-light 业务错误在 error 字段(空数组/空字典算没错)
        val gwError = if (dict.has("error") && !dict.isNull("error")) {
            dict.opt("error")
        } else null
        val hasError = when (gwError) {
            is JSONObject -> gwError.length() > 0
            is JSONArray -> gwError.length() > 0
            is String -> gwError.isNotEmpty()
            else -> false
        }
        if (hasError) {
            val detail = gwErrorText(gwError)
            AppLog.error("Deezer", "$step gw error: $detail")
            throw DeezerException("$step 失败:$detail")
        }
        return dict
    }

    // MARK: 解析 / 公开接口

    private fun parseTrack(item: JSONObject): Track? {
        val id = item.xStr("id") ?: return null
        val title = item.xStr("title") ?: return null
        val artistObj = item.optJSONObject("artist")
        val album = item.optJSONObject("album")
        return Track(
            title = title,
            artist = artistObj?.xStr("name") ?: "",
            album = album?.xStr("title") ?: "未知专辑",
            durationSec = item.xInt("duration"),
            source = Source.DEEZER,
            sourceId = id,
            coverUrl = album?.xStr("cover_medium") ?: album?.xStr("cover"),
            quality = "FLAC",
            formatInfo = AudioFormatInfo(
                format = "FLAC", sampleRateHz = 44_100, bitDepth = 16,
            ),
            artistId = artistObj?.xStr("id") ?: "",
            albumId = album?.xStr("id") ?: "",
        )
    }

    private fun parsePlaylist(item: JSONObject): PlaylistItem? {
        val id = item.xStr("id") ?: return null
        val title = item.xStr("title") ?: return null
        return PlaylistItem(
            id = id, title = title,
            coverUrl = item.xStr("picture_medium") ?: item.xStr("picture"),
            source = Source.DEEZER,
            trackCount = item.xInt("nb_tracks"),
        )
    }

    private fun parseArtist(item: JSONObject): ArtistItem? {
        val id = item.xStr("id") ?: return null
        val name = item.xStr("name") ?: return null
        return ArtistItem(
            id = id, name = name,
            coverUrl = item.xStr("picture_medium") ?: item.xStr("picture"),
            source = Source.DEEZER,
        )
    }

    private fun parseAlbum(item: JSONObject): AlbumItem? {
        val id = item.xStr("id") ?: return null
        val title = item.xStr("title") ?: return null
        return AlbumItem(
            id = id, title = title,
            artist = item.optJSONObject("artist")?.xStr("name") ?: "",
            coverUrl = item.xStr("cover_medium") ?: item.xStr("cover"),
            source = Source.DEEZER,
            year = item.xStr("release_date")?.take(4) ?: "",
        )
    }

    private suspend fun publicGet(
        path: String,
        query: Map<String, String> = emptyMap(),
    ): JSONObject? {
        val qs = query.entries.joinToString("&") { "${it.key}=${Net.enc(it.value)}" }
        val url = if (qs.isEmpty()) "$PUBLIC_BASE$path" else "$PUBLIC_BASE$path?$qs"
        val resp = Net.getRaw(url)
        if (resp == null) {
            AppLog.error("Deezer", "公开接口 $path 网络失败")
            return null
        }
        AppLog.log("Deezer", "GET $path -> HTTP ${resp.status}(${resp.body.length}B)")
        if (resp.status != 200) return null
        val dict = resp.json ?: return null
        val error = dict.optJSONObject("error")
        if (error != null && error.length() > 0) {
            AppLog.warn("Deezer", "公开接口 $path 返回 error")
            return null
        }
        return dict
    }

    private suspend fun publicItems(
        path: String,
        query: Map<String, String> = emptyMap(),
    ): List<JSONObject> =
        publicGet(path, query)?.optJSONArray("data")?.xObjects() ?: emptyList()

    /** 搜索走公开接口(免登录);分区只在填了 ARL 后出现,没填返回空 */
    suspend fun search(query: String): List<Track> {
        if (arl.isNullOrEmpty()) {
            AppLog.warn("Deezer", "搜索跳过:没填 ARL")
            return emptyList()
        }
        AppLog.log("Deezer", "搜索「$query」")
        val items = publicItems("/search", mapOf("q" to query, "limit" to "20"))
        val tracks = items.mapNotNull { parseTrack(it) }
        AppLog.log("Deezer", "搜索返回 ${tracks.size} 首")
        return tracks
    }

    suspend fun searchArtists(query: String): List<ArtistItem> {
        val artists = publicItems("/search/artist", mapOf("q" to query, "limit" to "20"))
            .mapNotNull { parseArtist(it) }
        AppLog.log("Deezer", "搜歌手「$query」返回 ${artists.size} 位")
        return artists
    }

    // MARK: 发现页官方榜单/歌单(公开接口,没填 ARL 也显示;点歌播放才需要 ARL)

    /** 官方热门单曲榜 chart/0/tracks */
    suspend fun chartTracks(): List<Track> {
        val tracks = publicItems("/chart/0/tracks", mapOf("limit" to "20"))
            .mapNotNull { parseTrack(it) }
        AppLog.log("Deezer", "官方榜单返回 ${tracks.size} 首")
        return tracks
    }

    /** 官方热门歌单 chart/0/playlists */
    suspend fun chartPlaylists(): List<PlaylistItem> {
        val playlists = publicItems("/chart/0/playlists", mapOf("limit" to "20"))
            .mapNotNull { parsePlaylist(it) }
        AppLog.log("Deezer", "官方歌单返回 ${playlists.size} 张")
        return playlists
    }

    /** 中文歌单:按华语关键词搜公开 /search/playlist,筛掉无关英文单,中文标题排前面 */
    suspend fun chinesePlaylists(): List<PlaylistItem> {
        val batches = coroutineScope {
            ChinesePlaylist.keywords.map { keyword ->
                async {
                    publicItems(
                        "/search/playlist",
                        mapOf("q" to keyword, "limit" to "20"),
                    ).mapNotNull { item ->
                        val title = item.xStr("title") ?: return@mapNotNull null
                        if (!ChinesePlaylist.matches(
                                title, item.xStr("description"),
                            )
                        ) {
                            return@mapNotNull null
                        }
                        parsePlaylist(item)
                    }
                }
            }.awaitAll()
        }
        val seen = mutableSetOf<String>()
        val merged = batches.flatten().filter { seen.add(it.id) }
        val sorted = merged.withIndex()
            .sortedWith(
                compareBy(
                    { ChinesePlaylist.score(it.value.title) },
                    { it.index },
                )
            )
            .map { it.value }
        AppLog.log("Deezer", "中文歌单搜到 ${sorted.size} 张")
        return sorted.take(20)
    }

    /** 官方歌单曲目 playlist/{id}/tracks */
    suspend fun playlistTracks(id: String): List<Track> {
        val tracks = publicItems("/playlist/$id/tracks", mapOf("limit" to "100"))
            .mapNotNull { parseTrack(it) }
        AppLog.log("Deezer", "歌单曲目返回 ${tracks.size} 首")
        return tracks
    }

    // MARK: 歌手页 / 专辑栏 / 歌手栏(公开接口)

    private suspend fun resolveArtistId(artistId: String, name: String): String? {
        if (artistId.isNotEmpty()) return artistId
        if (name.isBlank()) return null
        val best = searchArtists(name).maxByOrNull { nameScore(it.name, name) }
            ?: return null
        return if (nameScore(best.name, name) >= 2) best.id else null
    }

    /** 歌手热门歌曲 artist/{id}/top,拿不到退回搜歌筛歌手 */
    suspend fun artistTopTracks(artistId: String, name: String): List<Track> {
        val id = resolveArtistId(artistId, name)
        if (id != null) {
            val tracks = publicItems("/artist/$id/top", mapOf("limit" to "20"))
                .mapNotNull { parseTrack(it) }
            if (tracks.isNotEmpty()) {
                AppLog.log("Deezer", "歌手「$name」热门歌曲 ${tracks.size} 首")
                return tracks
            }
        }
        return search(name).filter { nameScore(it.artist, name) >= 2 }.take(20)
    }

    /** 歌手专辑 artist/{id}/albums,拿不到退回搜专辑筛歌手 */
    suspend fun artistAlbums(artistId: String, name: String): List<AlbumItem> {
        val id = resolveArtistId(artistId, name)
        if (id != null) {
            val albums = publicItems("/artist/$id/albums", mapOf("limit" to "50"))
                .mapNotNull { parseAlbum(it) }
            if (albums.isNotEmpty()) {
                AppLog.log("Deezer", "歌手「$name」专辑 ${albums.size} 张")
                return albums
            }
        }
        return publicItems("/search/album", mapOf("q" to name, "limit" to "20"))
            .mapNotNull { parseAlbum(it) }
            .filter { nameScore(it.artist, name) >= 2 }
            .take(20)
    }

    /** 专辑曲目 album/{id}/tracks */
    suspend fun albumTracks(id: String): List<Track> {
        val tracks = publicItems("/album/$id/tracks", mapOf("limit" to "100"))
            .mapNotNull { parseTrack(it) }
        AppLog.log("Deezer", "专辑曲目返回 ${tracks.size} 首")
        return tracks
    }

    /** 相关歌单:按歌手名搜歌单,标题/描述带歌手名的排前面 */
    suspend fun relatedPlaylists(name: String): List<PlaylistItem> {
        val items = publicItems("/search/playlist", mapOf("q" to name, "limit" to "20"))
        val scored = items.mapNotNull { item ->
            val playlist = parsePlaylist(item) ?: return@mapNotNull null
            val score = maxOf(
                nameScore(playlist.title, name),
                nameScore(item.xStr("description") ?: "", name),
            )
            playlist to score
        }
        val related = scored.filter { it.second >= 1 }
        val pool = if (related.isEmpty()) scored else related
        val sorted = pool.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<Pair<PlaylistItem, Int>>> {
                    it.value.second
                }.thenBy { it.index }
            )
            .map { it.value.first }
        AppLog.log("Deezer", "歌手「$name」相关歌单 ${sorted.size} 张")
        return sorted.take(20)
    }

    /** 热门专辑 chart/0/albums */
    suspend fun hotAlbums(): List<AlbumItem> {
        val albums = publicItems("/chart/0/albums", mapOf("limit" to "20"))
            .mapNotNull { parseAlbum(it) }
        AppLog.log("Deezer", "热门专辑 ${albums.size} 张")
        return albums
    }

    /** 热门歌手 chart/0/artists */
    suspend fun hotArtists(): List<ArtistItem> {
        val artists = publicItems("/chart/0/artists", mapOf("limit" to "20"))
            .mapNotNull { parseArtist(it) }
        AppLog.log("Deezer", "热门歌手 ${artists.size} 位")
        return artists
    }

    // MARK: 歌词

    /**
     * 歌词:gw-light song.getLyrics(要 ARL 会话),
     * LYRICS_SYNC_JSON 是带时间戳的行,拼成 LRC;
     * 没有同步就退 LYRICS_TEXT 纯文本。失败静默 null。
     */
    suspend fun lyrics(track: Track): String? {
        val current = arl
        if (current.isNullOrEmpty() || track.sourceId.isEmpty()) return null
        val dict = try {
            gwAuthed(
                method = "song.getLyrics", arl = current,
                body = JSONObject().put("sng_id", track.sourceId),
                step = "Deezer 取歌词(song.getLyrics)",
            )
        } catch (e: Exception) {
            AppLog.log("歌词", "Deezer 没拿到:${e.message}")
            return null
        }
        val results = dict.optJSONObject("results") ?: return null
        val sync = results.optJSONArray("LYRICS_SYNC_JSON")?.xObjects()
        if (!sync.isNullOrEmpty()) {
            val lines = sync.mapNotNull { item ->
                val text = item.xStr("line")?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val stamp = item.xStr("lrc_timestamp")
                if (!stamp.isNullOrEmpty()) {
                    return@mapNotNull if (stamp.startsWith("[")) {
                        "$stamp$text"
                    } else {
                        "[$stamp]$text"
                    }
                }
                val ms = item.xInt("milliseconds")
                if (ms > 0) {
                    val total = ms / 1000
                    return@mapNotNull "[%02d:%02d.%02d]%s".format(
                        total / 60, total % 60, (ms % 1000) / 10, text,
                    )
                }
                null
            }
            if (lines.size >= 3) return lines.joinToString("\n")
        }
        return results.xStr("LYRICS_TEXT")
    }

    // MARK: 取流

    private data class MediaInfo(val url: String, val format: String)

    /**
     * 拿加密文件下载地址:getUserData -> song.getData(TRACK_TOKEN)
     * -> media get_url。get_url 先一次要 FLAC/MP3_320/MP3_128,
     * 被拒(没无损权限时整单报错)就逐档降:MP3_320/MP3_128 -> MP3_128。
     * 返回的 StreamPlan deezerDecrypt=true,下载侧按 2048 条纹解密;
     * trackId 是实际文件对应的 id(FALLBACK 替代版用替代版 id 派生密钥)。
     * 全失败返回 null,上层换源(失败原因记日志)。
     */
    suspend fun streamPlan(track: Track): StreamPlan? {
        val current = arl
        if (current.isNullOrEmpty() || track.sourceId.isEmpty()) {
            AppLog.warn("Deezer", "取下载地址跳过:没填 ARL 或曲目缺 id")
            return null
        }
        AppLog.log("Deezer", "取下载地址「${track.title}」id=${track.sourceId}")
        return try {
            val session = DeezerSession.info(current)
            // body 键名大写 SNG_ID、值字符串(deemix/streamrip 同款;
            // 小写 sng_id 数字会被网关拒)
            val songDict = gwAuthed(
                method = "song.getData", arl = current,
                body = JSONObject().put("SNG_ID", track.sourceId),
                step = "Deezer 取歌曲凭证(song.getData)",
            )
            val results = songDict.optJSONObject("results")
                ?: throw DeezerException("Deezer 取歌曲凭证失败:返回里没有 results")
            // TRACK_TOKEN 正常在 results 顶层;地区锁曲目在
            // FALLBACK(同歌另一发行版)里,个别在 DATA 里
            val fallback = results.optJSONObject("FALLBACK")
            if (fallback != null) {
                AppLog.log("Deezer", "song.getData 带 FALLBACK(地区锁),用替代版")
            }
            val trackToken = results.xStr("TRACK_TOKEN")
                ?: fallback?.xStr("TRACK_TOKEN")
                ?: results.optJSONObject("DATA")?.xStr("TRACK_TOKEN")
                ?: run {
                    AppLog.error("Deezer", "song.getData 没有 TRACK_TOKEN(地区限制或已下架)")
                    throw DeezerException(
                        "Deezer 取歌曲凭证失败:没有 TRACK_TOKEN(地区限制或已下架)"
                    )
                }
            // 解密密钥按实际文件 id 派生:FALLBACK 替代版用它的 SNG_ID
            val effectiveId = fallback?.xStr("SNG_ID")
                ?: results.xStr("SNG_ID")
                ?: track.sourceId
            AppLog.log("Deezer", "拿到 TRACK_TOKEN,开始 get_url 逐档要")
            var lastError = "Deezer 拿下载地址失败"
            var plan: StreamPlan? = null
            for (formats in listOf(
                listOf("FLAC", "MP3_320", "MP3_128"),
                listOf("MP3_320", "MP3_128"),
                listOf("MP3_128"),
            )) {
                try {
                    val info = mediaUrl(session.licenseToken, trackToken, formats)
                    // song.getData 带各档文件大小
                    val sizeKey = when (info.format) {
                        "FLAC" -> "FILESIZE_FLAC"
                        "MP3_320" -> "FILESIZE_MP3_320"
                        else -> "FILESIZE_MP3_128"
                    }
                    var sizeBytes = results.xLong(sizeKey)
                    if (sizeBytes <= 0) sizeBytes = fallback?.xLong(sizeKey) ?: 0L
                    val formatInfo = when (info.format) {
                        "FLAC" -> AudioFormatInfo(
                            format = "FLAC", sampleRateHz = 44_100,
                            bitDepth = 16, sizeBytes = sizeBytes,
                        )
                        "MP3_320" -> AudioFormatInfo(
                            format = "MP3", sampleRateHz = 44_100,
                            bitrateKbps = 320, sizeBytes = sizeBytes,
                        )
                        else -> AudioFormatInfo(
                            format = "MP3", sampleRateHz = 44_100,
                            bitrateKbps = 128, sizeBytes = sizeBytes,
                        )
                    }
                    AppLog.log(
                        "Deezer",
                        "下载地址成功 format=${info.format} " +
                            "大小=${if (sizeBytes > 0) sizeBytes.toString() else "?"}B " +
                            AppLog.url(info.url),
                    )
                    plan = StreamPlan(
                        kind = StreamPlan.Kind.DIRECT,
                        url = info.url,
                        ext = if (info.format == "FLAC") "flac" else "mp3",
                        formatInfo = formatInfo,
                        deezerDecrypt = true,
                        trackId = effectiveId,
                    )
                    break
                } catch (e: DeezerException) {
                    lastError = e.message ?: lastError
                    AppLog.warn(
                        "Deezer",
                        "要 ${formats.joinToString("/")} 失败:$lastError",
                    )
                }
            }
            if (plan == null) {
                AppLog.error("Deezer", "get_url 三档全失败:$lastError")
            }
            plan
        } catch (e: DeezerException) {
            AppLog.error("Deezer", "取下载地址失败:${e.message}")
            null
        } catch (e: Exception) {
            AppLog.error("Deezer", "取下载地址异常:${e.message}")
            null
        }
    }

    /** media.deezer.com get_url 一次请求,失败抛带步骤名的错 */
    private suspend fun mediaUrl(
        licenseToken: String,
        trackToken: String,
        formats: List<String>,
    ): MediaInfo {
        val formatsJson = JSONArray()
        for (format in formats) {
            formatsJson.put(
                JSONObject()
                    .put("cipher", "BF_CBC_STRIPE")
                    .put("format", format)
            )
        }
        val payload = JSONObject()
            .put("license_token", licenseToken)
            .put(
                "media",
                JSONArray().put(
                    JSONObject()
                        .put("type", "FULL")
                        .put("formats", formatsJson)
                ),
            )
            .put("track_tokens", JSONArray().put(trackToken))
        val step = "Deezer 拿下载地址(get_url ${formats.firstOrNull() ?: ""})"
        AppLog.log("Deezer", "$step 请求 formats=${formats.joinToString("/")}")
        val resp = Net.postRaw(
            "https://media.deezer.com/v1/get_url",
            payload.toString(), "application/json",
            mapOf(
                "Origin" to "https://www.deezer.com",
                "Referer" to "https://www.deezer.com/",
            ),
        ) ?: throw DeezerException("$step 网络失败,检查网络/代理")
        AppLog.log("Deezer", "$step -> HTTP ${resp.status}(${resp.body.length}B)")
        if (resp.status != 200) {
            throw DeezerException("$step 失败:HTTP ${resp.status}")
        }
        val first = resp.json?.optJSONArray("data")?.optJSONObject(0)
            ?: throw DeezerException("$step 失败:返回里没有 data")
        val errors = first.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            val code = errors.optJSONObject(0)?.xInt("code") ?: 0
            AppLog.warn("Deezer", "$step 被拒,错误码 $code")
            // 2002 = 地区/版权限制;其余多半是没对应音质权限,上层降档
            throw DeezerException(
                if (code == 2002) {
                    "Deezer 这首地区限制播不了(错误 2002)"
                } else {
                    "$step 被拒(错误 $code,账号可能没这个音质权限)"
                }
            )
        }
        val media = first.optJSONArray("media")?.optJSONObject(0)
        val url = media?.optJSONArray("sources")?.optJSONObject(0)?.xStr("url")
        if (media == null || url == null || !url.startsWith("http")) {
            AppLog.error("Deezer", "$step 返回里没有下载链接")
            throw DeezerException("$step 失败:返回里没有下载链接")
        }
        val format = media.xStr("format") ?: formats.firstOrNull() ?: "MP3_128"
        return MediaInfo(url, format)
    }
}

// MARK: - Deezer 条纹解密
//
// 文件按 2048 字节分块,下标 %3==0 的整块用 Blowfish-CBC
// (IV 固定 00..07,每块重新初始化)加密,尾部不满 2048 的块
// 不加密。密钥由歌曲 id 派生:md5(id) 十六进制串前 16 字符与
// 后 16 字符、再与固定串逐字 XOR(同 iOS Blowfish.deezerKey)。

object DeezerDecrypt {

    private val IV = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)

    /**
     * 解密一个 2048 块:chunkIndex %3!=0 或块不满 2048 原样返回。
     * 边下边解密时按整文件块序号传 chunkIndex
     * (Range 分段并行时是段偏移/2048 起算)。
     */
    fun decryptChunk(data: ByteArray, chunkIndex: Long, trackId: String): ByteArray {
        if (chunkIndex % 3L != 0L || data.size != 2048) return data
        return runCatching {
            val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(deezerKey(trackId), "Blowfish"),
                IvParameterSpec(IV),
            )
            cipher.doFinal(data)
        }.getOrElse {
            AppLog.error("Deezer", "条纹解密失败:${it.message}")
            data
        }
    }

    /** 整文件解密(下完再解的兜底路径);尾部不满一块原样保留 */
    fun decryptFile(data: ByteArray, trackId: String): ByteArray {
        val out = ByteArray(data.size)
        var offset = 0
        var index = 0L
        while (offset < data.size) {
            val end = minOf(offset + 2048, data.size)
            val chunk = data.copyOfRange(offset, end)
            decryptChunk(chunk, index, trackId).copyInto(out, offset)
            offset = end
            index++
        }
        return out
    }

    private fun deezerKey(trackId: String): ByteArray {
        val hex = Net.md5(trackId).toByteArray(Charsets.UTF_8)
        val secret = "g4el58wc0zvf9na1".toByteArray(Charsets.UTF_8)
        if (hex.size != 32) return secret
        return ByteArray(16) { i ->
            (hex[i].toInt() xor hex[i + 16].toInt() xor secret[i].toInt()).toByte()
        }
    }
}

// MARK: - 四音源账号自检
//
// 启动时和进设置页时自动检测:私人服务器/Qobuz 用现有类的公开
// 状态(没有公开 ping 就只报已配置/未配置,不误判过期),
// Tidal token 有效(临期自动续,续不上/失效提示重登)、
// Deezer ARL 有效。结果记日志(不记任何凭证)。

object AccountHealth {

    /** 四家并行自检,返回顺序:私人服务器、Qobuz、Tidal、Deezer */
    suspend fun checkAll(): List<AccountStatus> = coroutineScope {
        AppLog.log("自检", "开始检测四音源账号")
        val subsonic = async { checkSubsonic() }
        val qobuz = async { checkQobuz() }
        val tidal = async { checkTidal() }
        val deezer = async { checkDeezer() }
        val results = listOf(
            subsonic.await(), qobuz.await(), tidal.await(), deezer.await(),
        )
        for (status in results) {
            AppLog.log(
                "自检",
                "${status.source.label}:${status.badgeText} ${status.detail}",
            )
        }
        AppLog.log("自检", "检测完成")
        results
    }

    private fun checkSubsonic(): AccountStatus {
        if (!Subsonic.isConfigured) {
            return AccountStatus(Source.SUBSONIC, "not_configured", "未配置")
        }
        val info = Subsonic.serverInfo
        return AccountStatus(
            Source.SUBSONIC, "ok",
            if (info.isNotEmpty()) info else "已配置",
        )
    }

    private fun checkQobuz(): AccountStatus {
        return if (Qobuz.isLoggedIn) {
            AccountStatus(Source.QOBUZ, "ok", "已登录")
        } else {
            AccountStatus(Source.QOBUZ, "not_configured", "未配置")
        }
    }

    private suspend fun checkTidal(): AccountStatus {
        if (!TidalService.isConfigured) {
            return AccountStatus(Source.TIDAL, "not_configured", "未配置")
        }
        // currentCreds 内部临期自动续,拿到最新凭证再校验
        val creds = TidalService.currentCreds()
            ?: return AccountStatus(Source.TIDAL, "not_configured", "未配置")
        val validated = TidalService.validate(creds.accessToken)
        if (validated != null) {
            return AccountStatus(Source.TIDAL, "ok", expiryDetail(validated.second))
        }
        // 校验不过:有 refresh 再强制续一次试试
        val renewed = TidalService.forceRefresh()
        if (renewed != null) {
            val revalidated = TidalService.validate(renewed.accessToken)
            if (revalidated != null) {
                AppLog.log("自检", "Tidal 强制续期后恢复正常")
                return AccountStatus(
                    Source.TIDAL, "ok",
                    "地区 ${revalidated.second},已自动续期",
                )
            }
        }
        return AccountStatus(
            Source.TIDAL, "expired",
            "token 已失效,请在 Tidal 设置里重新登录",
        )
    }

    private fun expiryDetail(country: String): String {
        val creds = TidalService.credentials ?: return "地区 $country"
        if (creds.expiresAt <= 0) return "地区 $country"
        val remain = creds.expiresAt - System.currentTimeMillis() / 1000
        if (remain <= 0) return "地区 $country"
        return "地区 $country,token 还剩约 ${maxOf(remain / 60, 1)} 分钟" +
            if (creds.refreshToken.isNotEmpty()) ",会自动续" else ""
    }

    private suspend fun checkDeezer(): AccountStatus {
        if (!DeezerService.isConfigured) {
            return AccountStatus(Source.DEEZER, "not_configured", "未配置")
        }
        return if (DeezerService.validate()) {
            AccountStatus(Source.DEEZER, "ok", "ARL 有效")
        } else {
            AccountStatus(
                Source.DEEZER, "expired",
                "ARL 无效或网络不通,请重新填 ARL",
            )
        }
    }
}
