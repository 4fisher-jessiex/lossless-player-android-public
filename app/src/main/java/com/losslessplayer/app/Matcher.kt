package com.losslessplayer.app

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 联网补全封面/专辑/歌词,移植 iOS MetadataMatcher.swift(任一来源成功即停,失败静默):
 * - 封面+专辑:iTunes Search → MusicBrainz + Cover Art Archive → Deezer(均免费免 key)
 * - 歌词:LRCLIB → 网易云音乐 → QQ 音乐,优先同步歌词存歌曲同目录同名 .lrc
 * 歌词三个来源与 cleanedLyrics 为 internal,供 LyricsAuto 多来源补全复用。
 * 专辑名先到先得:某来源只有专辑名没封面时保留专辑名,继续找下一家要封面。
 * 封面缓存到 coversDir/<安全名>.jpg(安全名以本地文件名为准,同 iOS)。
 */
object Matcher {

    /**
     * 给本地歌补封面/专辑/歌词,返回更新后的 Track
     * (album 补上、coverUrl 指向本地封面文件路径);已有封面/歌词的不重复联网。
     */
    suspend fun enrich(track: Track, coversDir: File): Track = withContext(Dispatchers.IO) {
        val artist = if (track.artist == "未知歌手") "" else track.artist
        val title = track.title
        var album = track.album
        var coverPath = coverFileFor(track, coversDir)?.absolutePath
            ?: track.coverUrl?.takeIf { it.isNotBlank() && !File(it).let { f -> f.isAbsolute && !f.exists() } }

        val needCover = coverPath == null
        val needAlbum = album.isEmpty() || album == "未知专辑"
        if (needCover || needAlbum) {
            // 封面顺序:iTunes → MusicBrainz/Cover Art Archive → Deezer
            var coverDone = false
            for (search in listOf(
                suspend { searchITunes(artist, title) },
                suspend { searchMusicBrainz(artist, title) },
                suspend { searchDeezer(artist, title) },
            )) {
                if (coverDone && !needAlbum) break
                val hit = runCatching { search() }.getOrNull() ?: continue
                if (needAlbum && album.let { it.isEmpty() || it == "未知专辑" }) {
                    hit.album?.takeIf { it.isNotBlank() }?.let { album = it }
                }
                if (!coverDone) {
                    val bytes = hit.coverData ?: hit.coverUrl?.let { downloadBytes(it) }
                    if (bytes != null && isImageData(bytes)) {
                        val file = File(coversDir, safeBaseName(track) + ".jpg")
                        val saved = runCatching {
                            coversDir.mkdirs()
                            file.writeBytes(bytes)
                        }.isSuccess
                        if (saved) {
                            coverPath = file.absolutePath
                            coverDone = true
                        }
                    }
                }
                if (coverDone && album.isNotEmpty() && album != "未知专辑") break
            }
        }

        // 歌词:同名 .lrc 已有就不查;顺序 LRCLIB → 网易云 → QQ,清洗校验后才算成功
        val lrcFile = lyricsFileFor(track)
        val localFile = track.localPath?.let { File(it) }
        if (localFile != null && lrcFile == null) {
            var lyrics = cleanedLyrics(runCatching {
                fetchLrclib(artist, title, track.durationSec)
            }.getOrNull())
            if (lyrics == null) {
                lyrics = cleanedLyrics(runCatching {
                    fetchNeteaseLyrics(artist, title, track.durationSec)
                }.getOrNull())
            }
            if (lyrics == null) {
                lyrics = cleanedLyrics(runCatching {
                    fetchQQLyrics(artist, title, track.durationSec)
                }.getOrNull())
            }
            if (!lyrics.isNullOrEmpty()) {
                runCatching {
                    File(localFile.parentFile, localFile.nameWithoutExtension + ".lrc")
                        .writeText(lyrics, Charsets.UTF_8)
                }
            }
        }

        track.copy(album = album, coverUrl = coverPath)
    }

    /** 已缓存的封面文件(coversDir/<安全名>.jpg),没有返回 null */
    fun coverFileFor(track: Track, coversDir: File): File? =
        File(coversDir, safeBaseName(track) + ".jpg").takeIf { it.isFile && it.length() > 0 }

    /** 歌曲同目录同名 .lrc,没有(或非本地歌)返回 null */
    fun lyricsFileFor(track: Track): File? {
        val local = track.localPath?.let { File(it) } ?: return null
        val parent = local.parentFile ?: return null
        return File(parent, local.nameWithoutExtension + ".lrc")
            .takeIf { it.isFile && it.length() > 0 }
    }

    /** 读歌词:同名 .lrc 内容;没有返回 null(安卓无标准内嵌歌词字段,不读内嵌) */
    fun readLyrics(track: Track): String? = runCatching {
        lyricsFileFor(track)?.readText(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * 封面缓存的安全文件名(不含扩展名):本地歌用文件名(同 iOS cachedCoverURL),
     * 否则「歌手 - 歌名」;非法字符换下划线,截断防超长。
     */
    internal fun safeBaseName(track: Track): String {
        val raw = track.localPath?.let { File(it).nameWithoutExtension }
            ?: "${track.artist} - ${track.title}"
        val safe = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim()
        return safe.ifEmpty { "cover" }.take(120)
    }

    // MARK: - 封面命中

    private class CoverHit(val album: String?, val coverUrl: String?, val coverData: ByteArray? = null)

    /** 按文件头判断是不是图片,避免把错误页 HTML 之类缓存成封面 */
    private fun isImageData(data: ByteArray): Boolean {
        if (data.size < 3) return false
        fun b(i: Int) = data[i].toInt() and 0xFF
        if (b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF) return true // JPEG
        if (data.size >= 4 && b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47) return true // PNG
        if (data.size >= 4 && b(0) == 0x47 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x38) return true // GIF
        if (b(0) == 0x42 && b(1) == 0x4D) return true // BMP
        if (data.size >= 12 && b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x46 &&
            b(8) == 0x57 && b(9) == 0x45 && b(10) == 0x42 && b(11) == 0x50
        ) return true // WebP
        return false
    }

    private fun downloadBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? =
        runCatching {
            val builder = Request.Builder().url(url)
                .header("User-Agent", "LosslessPlayer/1.0 (Android)")
            for ((k, v) in headers) builder.header(k, v)
            Net.client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull()

    // MARK: - iTunes Search(封面来源 1)

    private suspend fun searchITunes(artist: String, title: String): CoverHit? {
        // 繁简各查一次:文件名歌手常是繁体(許嵩),iTunes 库里多为简体/英文
        for (term in searchTerms(artist, title)) {
            val url = "https://itunes.apple.com/search?term=${Net.enc(term)}" +
                "&entity=song&limit=10&country=CN"
            val results = Net.getJson(url)?.optJSONArray("results") ?: continue
            if (results.length() == 0) continue
            // 挑 artistName/trackName 与目标最接近的一条,别乱配(歌名 x2,阈值 >=2)
            val best = results.mObjects().maxByOrNull { item ->
                similarity(item.mStr("artistName") ?: "", artist) +
                    similarity(item.mStr("trackName") ?: "", title) * 2
            } ?: continue
            val score = similarity(best.mStr("artistName") ?: "", artist) +
                similarity(best.mStr("trackName") ?: "", title) * 2
            if (score < 2) continue
            return CoverHit(
                album = best.mStr("collectionName"),
                coverUrl = best.mStr("artworkUrl100")?.replace("100x100bb", "600x600bb"),
            )
        }
        return null
    }

    // MARK: - MusicBrainz + Cover Art Archive(封面来源 2)

    /** MusicBrainz 限速 1 请求/秒:串行预约时间槽,并发补全时也不会同时打过去 */
    private val musicBrainzMutex = Mutex()
    @Volatile private var musicBrainzLastAt = 0L

    private suspend fun musicBrainzWaitTurn() {
        musicBrainzMutex.withLock {
            val now = System.currentTimeMillis()
            val earliest = musicBrainzLastAt + 1050
            if (earliest > now) delay(earliest - now)
            musicBrainzLastAt = System.currentTimeMillis()
        }
    }

    private class MbCandidate(
        val score: Int, val preference: Int, val date: String,
        val mbid: String, val album: String?,
    )

    /**
     * 用 recording 搜索(按歌名查曲目)再取其 releases。打分同 iTunes(阈值 >=2),
     * 候选发行版按分排序(专辑>EP>单曲,官方加分,精选/现场/混音减分,同分取发行早的)
     * 后逐个试 Cover Art Archive 的 front 封面,最多试 3 个;全没封面只带回专辑名。
     */
    private suspend fun searchMusicBrainz(artist: String, title: String): CoverHit? {
        var albumOnlyHit: CoverHit? = null
        val triedMbids = mutableSetOf<String>()
        for ((variantArtist, variantTitle) in nameVariants(artist, title)) {
            val parts = mutableListOf("recording:\"${luceneEscape(variantTitle)}\"")
            if (variantArtist.isNotEmpty()) parts += "artist:\"${luceneEscape(variantArtist)}\""
            val url = "https://musicbrainz.org/ws/2/recording/?query=" +
                Net.enc(parts.joinToString(" AND ")) + "&fmt=json&limit=10"
            musicBrainzWaitTurn()
            val recordings = Net.getJson(url, mapOf("User-Agent" to "LosslessPlayer/1.0 (Android)"))
                ?.optJSONArray("recordings") ?: continue
            if (recordings.length() == 0) continue

            val candidates = mutableListOf<MbCandidate>()
            for (recording in recordings.mObjects()) {
                val recordingTitle = recording.mStr("title") ?: continue
                val creditNames = recording.optJSONArray("artist-credit")?.mObjects()
                    ?.mapNotNull { credit ->
                        credit.mStr("name") ?: credit.optJSONObject("artist")?.mStr("name")
                    }.orEmpty()
                val artistScore = if (artist.isEmpty()) 0 else maxOf(
                    creditNames.maxOfOrNull { similarity(it, artist) } ?: 0,
                    similarity(creditNames.joinToString(" "), artist),
                )
                val score = artistScore + similarity(recordingTitle, title) * 2
                if (score < 2) continue
                val releases = recording.optJSONArray("releases") ?: continue
                for (release in releases.mObjects()) {
                    val mbid = release.mStr("id") ?: continue
                    if (!isValidMbid(mbid)) continue
                    var preference = 0
                    val group = release.optJSONObject("release-group")
                    when (group?.mStr("primary-type")) {
                        "Album" -> preference += 6
                        "EP" -> preference += 4
                        "Single" -> preference += 2
                    }
                    val secondary = group?.optJSONArray("secondary-types")
                    if (secondary != null) {
                        val types = (0 until secondary.length())
                            .mapNotNull { secondary.optString(it).takeIf { s -> s.isNotEmpty() } }
                        if ("Compilation" in types) preference -= 4
                        if ("Live" in types) preference -= 2
                        if ("Remix" in types) preference -= 2
                    }
                    if (release.mStr("status") == "Official") preference += 1
                    candidates += MbCandidate(
                        score, preference, release.mStr("date") ?: "9999",
                        mbid, release.mStr("title"),
                    )
                }
            }

            val unique = candidates
                .sortedWith(compareByDescending<MbCandidate> { it.score }
                    .thenByDescending { it.preference }.thenBy { it.date })
                .distinctBy { it.mbid }
            val first = unique.firstOrNull() ?: continue
            if (albumOnlyHit == null) albumOnlyHit = CoverHit(first.album, null)
            for (candidate in unique.take(3)) {
                if (!triedMbids.add(candidate.mbid)) continue
                val data = downloadBytes(
                    "https://coverartarchive.org/release/${candidate.mbid}/front"
                )
                if (data != null && isImageData(data)) {
                    return CoverHit(candidate.album, null, data)
                }
            }
        }
        return albumOnlyHit
    }

    private fun luceneEscape(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun isValidMbid(mbid: String): Boolean =
        mbid.length >= 32 && mbid.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '-' }

    // MARK: - Deezer(封面来源 3)

    private suspend fun searchDeezer(artist: String, title: String): CoverHit? {
        var albumOnlyHit: CoverHit? = null
        for (term in searchTerms(artist, title)) {
            val url = "https://api.deezer.com/search?q=${Net.enc(term)}&limit=10"
            val results = Net.getJson(url)?.optJSONArray("data") ?: continue
            if (results.length() == 0) continue
            val scored = results.mObjects().map { item ->
                val albumDict = item.optJSONObject("album")
                val score = similarity(
                    item.optJSONObject("artist")?.mStr("name") ?: "", artist
                ) + similarity(item.mStr("title") ?: "", title) * 2
                Triple(score, albumDict?.mStr("title"),
                    albumDict?.mStr("cover_xl") ?: albumDict?.mStr("cover_big")
                        ?: albumDict?.mStr("cover_medium"))
            }.sortedByDescending { it.first }
            val best = scored.firstOrNull() ?: continue
            if (best.first < 2) continue
            val hit = CoverHit(best.second, best.third)
            if (hit.coverUrl != null) return hit
            if (albumOnlyHit == null) albumOnlyHit = hit
        }
        return albumOnlyHit
    }

    // MARK: - LRCLIB(歌词来源 1)

    internal suspend fun fetchLrclib(artist: String, title: String, durationSec: Int): String? {
        for ((a, t) in nameVariants(artist, title)) {
            var url = "https://lrclib.net/api/get?artist_name=${Net.enc(a)}" +
                "&track_name=${Net.enc(t)}"
            if (durationSec > 0) url += "&duration=$durationSec"
            val json = Net.getJson(url) ?: continue
            json.mStr("syncedLyrics")?.let { return it }
            json.mStr("plainLyrics")?.let { return it }
        }
        // 精确查询没命中,再用 search 接口模糊查一次(阈值 >=3,时长差 <=3 秒加 2 分)
        for (term in searchTerms(artist, title)) {
            val text = Net.getText("https://lrclib.net/api/search?q=${Net.enc(term)}") ?: continue
            val list = runCatching { JSONArray(text) }.getOrNull() ?: continue
            val best = list.mObjects().maxByOrNull { item ->
                var score = similarity(item.mStr("artistName") ?: "", artist) +
                    similarity(item.mStr("trackName") ?: "", title) * 2
                val d = item.mDouble("duration")
                if (durationSec > 0 && d > 0 && kotlin.math.abs(d - durationSec) <= 3) score += 2
                score
            } ?: continue
            var bestScore = similarity(best.mStr("artistName") ?: "", artist) +
                similarity(best.mStr("trackName") ?: "", title) * 2
            val bd = best.mDouble("duration")
            if (durationSec > 0 && bd > 0 && kotlin.math.abs(bd - durationSec) <= 3) bestScore += 2
            if (bestScore < 3) continue
            best.mStr("syncedLyrics")?.let { return it }
            best.mStr("plainLyrics")?.let { return it }
        }
        return null
    }

    // MARK: - 网易云音乐(歌词来源 2)

    private const val BROWSER_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    private val neteaseHeaders = mapOf("Referer" to "https://music.163.com", "User-Agent" to BROWSER_UA)
    private val qqHeaders = mapOf("Referer" to "https://y.qq.com/", "User-Agent" to BROWSER_UA)

    private class LyricsCandidate(val score: Int, val id: String)

    /** 简体名优先查;阈值 >=3,时长差 <=3 秒加 2 分;过线候选按分试前 3 个 */
    internal suspend fun fetchNeteaseLyrics(artist: String, title: String, durationSec: Int): String? {
        for (term in simplifiedFirstSearchTerms(artist, title)) {
            val url = "https://music.163.com/api/search/get/web?csrf_token=&type=1" +
                "&s=${Net.enc(term)}&offset=0&limit=10"
            val songs = Net.getJson(url, neteaseHeaders)
                ?.optJSONObject("result")?.optJSONArray("songs") ?: continue
            if (songs.length() == 0) continue
            val candidates = songs.mObjects().mapNotNull { song ->
                val id = song.mStr("id") ?: return@mapNotNull null
                val artistList = song.optJSONArray("artists") ?: song.optJSONArray("ar")
                val names = artistList?.mObjects()?.mapNotNull { it.mStr("name") }.orEmpty()
                var score = (names.maxOfOrNull { similarity(it, artist) } ?: 0) +
                    similarity(song.mStr("name") ?: "", title) * 2
                val durationMs = song.mDouble("duration").takeIf { it > 0 } ?: song.mDouble("dt")
                if (durationSec > 0 && durationMs > 0 &&
                    kotlin.math.abs(durationMs / 1000 - durationSec) <= 3
                ) score += 2
                LyricsCandidate(score, id)
            }.sortedByDescending { it.score }

            for (candidate in candidates.filter { it.score >= 3 }.take(3)) {
                val lyricUrl = "https://music.163.com/api/song/lyric?id=${candidate.id}" +
                    "&lv=1&kv=1&tv=-1"
                val lyric = Net.getJson(lyricUrl, neteaseHeaders)
                    ?.optJSONObject("lrc")?.mStr("lyric") ?: continue
                cleanedLyrics(lyric)?.let { return it }
            }
        }
        return null
    }

    // MARK: - QQ 音乐(歌词来源 3)

    /** 简体名优先查;打分/阈值/时长加分同网易云。nobase64=1 明文,仍做实体/base64 兜底 */
    internal suspend fun fetchQQLyrics(artist: String, title: String, durationSec: Int): String? {
        for (term in simplifiedFirstSearchTerms(artist, title)) {
            val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
                "?format=json&p=1&n=10&w=${Net.enc(term)}"
            val list = jsonAllowingJsonp(Net.getText(url, qqHeaders))
                ?.optJSONObject("data")?.optJSONObject("song")
                ?.optJSONArray("list") ?: continue
            if (list.length() == 0) continue
            val candidates = list.mObjects().mapNotNull { song ->
                val songmid = song.mStr("songmid") ?: return@mapNotNull null
                val names = song.optJSONArray("singer")?.mObjects()
                    ?.mapNotNull { it.mStr("name") }.orEmpty()
                var score = (names.maxOfOrNull { similarity(it, artist) } ?: 0) +
                    similarity(song.mStr("songname") ?: "", title) * 2
                val interval = song.mDouble("interval")
                if (durationSec > 0 && interval > 0 &&
                    kotlin.math.abs(interval - durationSec) <= 3
                ) score += 2
                LyricsCandidate(score, songmid)
            }.sortedByDescending { it.score }

            for (candidate in candidates.filter { it.score >= 3 }.take(3)) {
                val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                    "?songmid=${candidate.id}&format=json&nobase64=1"
                val lyric = jsonAllowingJsonp(Net.getText(lyricUrl, qqHeaders))
                    ?.mStr("lyric") ?: continue
                cleanedLyrics(decodePossibleBase64(lyric))?.let { return it }
            }
        }
        return null
    }

    /** QQ 接口偶尔返回 JSONP 包裹 MusicJsonCallback({...}),兜底剥一层 */
    private fun jsonAllowingJsonp(text: String?): JSONObject? {
        if (text.isNullOrBlank()) return null
        runCatching { return JSONObject(text) }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    // MARK: - 歌词清洗

    /**
     * 去掉信息行(作词/作曲/编曲/制作人等)与 [ti:]/[ar:] 等元数据标签
     * ([offset:] 保留,它影响时间轴),保留时间轴行;纯文本歌词也接受。
     * 校验:清洗后至少 3 行有内容,否则视为没拿到。
     */
    internal fun cleanedLyrics(raw: String?): String? {
        if (raw == null) return null
        val decoded = decodeHtmlEntities(raw)
            .replace("\r\n", "\n").replace("\r", "\n")
        val kept = mutableListOf<String>()
        var contentLines = 0
        for (line in decoded.split("\n")) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (isMetadataTagLine(trimmed)) {
                if (trimmed.lowercase().startsWith("[offset:")) kept += trimmed
                continue
            }
            val content = stripTimestamps(trimmed).trim()
            if (content.isEmpty()) continue // 只有时间轴没有字的行
            if (isCreditLine(content)) continue
            kept += trimmed
            contentLines++
        }
        if (contentLines < 3) return null
        return kept.joinToString("\n")
    }

    /** 整行是 [ti:...]/[ar:...] 这类字母键元数据标签(时间轴 [00:12] 不算) */
    private fun isMetadataTagLine(line: String): Boolean {
        if (!line.startsWith("[") || !line.endsWith("]")) return false
        val inside = line.substring(1, line.length - 1)
        val colon = inside.indexOf(':')
        if (colon <= 0) return false
        val key = inside.substring(0, colon)
        return key.all { it.isLetter() || it == '#' }
    }

    /** 去掉行首一个或多个时间轴 [mm:ss.xx],返回歌词内容部分 */
    private fun stripTimestamps(line: String): String {
        var rest = line
        while (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close < 0) break
            val inside = rest.substring(1, close)
            if (inside.isEmpty() || !inside[0].isDigit() || !inside.contains(':')) break
            rest = rest.substring(close + 1).trimStart(' ', '\t')
        }
        return rest
    }

    /**
     * 作词/作曲/编曲/制作人等信息行:关键词开头且后面跟冒号/空格/斜杠才算,
     * 避免误伤「词不达意」这类正常歌词行(单字「词/曲」只认冒号)。
     */
    private fun isCreditLine(content: String): Boolean {
        if (content.contains("未经许可") || content.contains("版权所有")) return true
        val lowered = content.lowercase()
        for (prefix in listOf("lyrics by", "music by", "produced by",
            "arranged by", "composed by", "written by")) {
            if (lowered.startsWith(prefix)) return true
        }
        val keywords = listOf(
            "作词人", "作曲人", "作词", "作曲", "编曲", "制作人", "制作",
            "词曲", "填词", "谱曲", "混音师", "混音", "母带工程师", "母带",
            "录音师", "录音", "演唱", "歌手", "专辑", "歌曲",
            "发行公司", "发行", "出品公司", "出品", "监制", "统筹", "企划",
            "和声", "吉他", "贝斯", "鼓手", "键盘", "弦乐", "版权",
            "OP", "SP", "词", "曲",
        )
        for (keyword in keywords) {
            if (!content.startsWith(keyword)) continue
            val rest = content.substring(keyword.length)
            if (rest.isEmpty() || rest.startsWith(":") || rest.startsWith("：")
                || rest.startsWith("/")
            ) return true
            if (keyword.length > 1 && (rest.startsWith(" ") || rest.startsWith("\t"))) return true
        }
        return false
    }

    /** 解码 HTML 实体:&#58; &#10; &#x3A; &amp; 等(QQ 歌词常见) */
    private fun decodeHtmlEntities(text: String): String {
        var result = text
        for ((entity, replacement) in listOf(
            "&nbsp;" to " ", "&quot;" to "\"", "&apos;" to "'",
            "&#39;" to "'", "&lt;" to "<", "&gt;" to ">",
        )) {
            result = result.replace(entity, replacement)
        }
        result = Regex("&#(x[0-9A-Fa-f]+|[0-9]+);").replace(result) { match ->
            val codeText = match.groupValues[1]
            val value = if (codeText.startsWith("x") || codeText.startsWith("X")) {
                codeText.drop(1).toIntOrNull(16)
            } else codeText.toIntOrNull()
            if (value != null && value in 0..0x10FFFF) {
                String(Character.toChars(value))
            } else match.value
        }
        // &amp; 最后解,避免把 &amp;#58; 二次解码
        return result.replace("&amp;", "&")
    }

    /**
     * QQ 歌词兜底:nobase64=1 本应是明文,若仍像 base64(单行、无时间轴、
     * 解出来是多行文本)就解一层,否则原样返回
     */
    private fun decodePossibleBase64(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length < 40 || trimmed.contains("\n") || trimmed.contains("[")) return text
        val compact = trimmed.filter { !it.isWhitespace() }
        if (!compact.all { it.isLetterOrDigit() || it in "+/=" }) return text
        val decoded = runCatching {
            String(Base64.decode(compact, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return text
        return if (decoded.contains("\n") || decoded.contains("[")) decoded else text
    }

    // MARK: - 工具

    /** 原名 + 繁转简,去重 */
    private fun nameVariants(artist: String, title: String): List<Pair<String, String>> {
        val variants = mutableListOf(artist to title)
        val sArtist = toSimplified(artist)
        val sTitle = toSimplified(title)
        if (sArtist != artist || sTitle != title) variants += sArtist to sTitle
        return variants
    }

    private fun searchTerms(artist: String, title: String): List<String> =
        nameVariants(artist, title).map { if (it.first.isEmpty()) it.second else "${it.first} ${it.second}" }

    /** 简体优先的搜索词(网易/QQ 用),与原名相同则只查一次 */
    private fun simplifiedFirstSearchTerms(artist: String, title: String): List<String> {
        val sArtist = toSimplified(artist)
        val sTitle = toSimplified(title)
        val variants = mutableListOf(sArtist to sTitle)
        if (sArtist != artist || sTitle != title) variants += artist to title
        return variants.map { if (it.first.isEmpty()) it.second else "${it.first} ${it.second}" }
    }

    /** 粗略相似度:繁简归一后,相等=3,互相包含=2,共同前缀>=2字=1 */
    private fun similarity(a: String, b: String): Int {
        val x = toSimplified(a).lowercase().trim()
        val y = toSimplified(b).lowercase().trim()
        if (x.isEmpty() || y.isEmpty()) return 0
        if (x == y) return 3
        if (x.contains(y) || y.contains(x)) return 2
        var prefix = 0
        while (prefix < minOf(x.length, y.length) && x[prefix] == y[prefix]) prefix++
        return if (prefix >= 2) 1 else 0
    }

    /** 常见繁简字映射(安卓无 iOS 的 Hant-Hans 变换,够歌手/歌名匹配用) */
    private fun toSimplified(text: String): String =
        text.map { T2S[it] ?: it }.joinToString("")

    private val T2S = mapOf(
        '陳' to '陈', '張' to '张', '學' to '学', '劉' to '刘', '華' to '华', '國' to '国',
        '榮' to '荣', '許' to '许', '傑' to '杰', '倫' to '伦', '鄭' to '郑', '鄧' to '邓',
        '麗' to '丽', '蘇' to '苏', '楊' to '杨', '黃' to '黄', '趙' to '赵', '吳' to '吴',
        '蕭' to '萧', '騰' to '腾', '樹' to '树', '韓' to '韩', '紅' to '红', '歡' to '欢',
        '愛' to '爱', '傷' to '伤', '夢' to '梦', '裡' to '里', '這' to '这', '麼' to '么',
        '沒' to '没', '還' to '还', '聽' to '听', '說' to '说', '話' to '话', '時' to '时',
        '間' to '间', '過' to '过', '來' to '来', '個' to '个', '們' to '们', '為' to '为',
        '與' to '与', '對' to '对', '開' to '开', '關' to '关', '門' to '门', '見' to '见',
        '貝' to '贝', '頁' to '页', '風' to '风', '飛' to '飞', '馬' to '马', '龍' to '龙',
        '雲' to '云', '電' to '电', '樂' to '乐', '觀' to '观', '視' to '视', '頻' to '频',
        '網' to '网', '絡' to '络', '孫' to '孙', '燕' to '燕', '蔡' to '蔡', '姿' to '姿',
        '敬' to '敬', '健' to '健', '朴' to '朴', '汪' to '汪', '峰' to '峰', '那' to '那',
        '英' to '英', '情' to '情', '俊' to '俊', '林' to '林', '周' to '周', '李' to '李',
    )
}

// org.json 小工具(文件私有)
private fun JSONObject.mStr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val s = opt(key)?.toString() ?: return null
    return s.takeIf { it.isNotEmpty() }
}

private fun JSONObject.mDouble(key: String): Double = when (val v = opt(key)) {
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull() ?: 0.0
    else -> 0.0
}

private fun JSONArray.mObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }
