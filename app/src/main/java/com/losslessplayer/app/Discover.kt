package com.losslessplayer.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 发现板块:只保留 Qobuz 官方推荐(新专辑/热门/编辑歌单)+ QQ 音乐榜单,
 * 同 iOS DiscoverView.swift。QQ 只是榜单列表,不做音源:榜单歌一律
 * preferQobuz=true、source=QOBUZ、sourceId 留空,点播按音源优先级
 * 先去私人服务器或 Qobuz 按歌名+歌手匹配,匹配不到再换另一家。
 * 各板块并发加载,哪个先回来哪个先回调 onSection(在调用方协程的调度器上回调,
 * UI 可直接改状态);接口挂了的板块静默不回调。
 */
object Discover {

    suspend fun load(onSection: (DiscoverSection) -> Unit) = coroutineScope {
        val jobs = listOf<suspend () -> DiscoverSection?>(
            {
                DiscoverSection("新专辑", "Qobuz 官方推荐",
                    albums = Qobuz.featuredNewAlbums())
            },
            {
                DiscoverSection("热门专辑", "Qobuz 大家都在听",
                    albums = Qobuz.featuredHotAlbums())
            },
            {
                DiscoverSection("编辑精选歌单", "Qobuz 官方推荐",
                    playlists = Qobuz.featuredPlaylists())
            },
            { DiscoverSection("热歌榜", "QQ 音乐 · 点歌走私人服务器/Qobuz", tracks = qq("26")) },
            { DiscoverSection("新歌榜", "QQ 音乐 · 点歌走私人服务器/Qobuz", tracks = qq("27")) },
        )
        for (job in jobs) {
            launch {
                val section = withContext(Dispatchers.IO) {
                    runCatching { job() }.getOrNull()
                } ?: return@launch
                if (section.albums.isNotEmpty() || section.playlists.isNotEmpty()
                    || section.tracks.isNotEmpty()
                ) {
                    // 回调改 UI 状态,异常不能冒泡成闪退
                    runCatching { onSection(section) }
                }
            }
        }
    }

    // MARK: - QQ 榜单接口(非官方,失败返回空静默隐藏;只取列表,不取播放地址)

    private const val BROWSER_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    private suspend fun fetchJson(url: String, referer: String): JSONObject? =
        Net.getJson(url, mapOf("User-Agent" to BROWSER_UA, "Referer" to referer))

    /** QQ 音乐榜单:26 热歌榜 / 27 新歌榜 */
    private suspend fun qq(topId: String): List<Track> {
        val url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg" +
            "?topid=$topId&format=json&inCharset=utf-8&outCharset=utf-8" +
            "&notice=0&platform=h5&needNewCode=1&tpl=3&page=detail&type=top"
        val dict = fetchJson(url, "https://y.qq.com/") ?: return emptyList()
        val songlist = dict.optJSONArray("songlist") ?: return emptyList()
        return songlist.dObjects().mapNotNull { entry ->
            val data = entry.optJSONObject("data") ?: return@mapNotNull null
            val title = data.dStr("songname") ?: return@mapNotNull null
            val artist = data.optJSONArray("singer")?.dObjects()
                ?.mapNotNull { it.dStr("name") }?.joinToString(" / ").orEmpty()
            val albummid = data.dStr("albummid")
            Track(
                title = title,
                artist = artist.ifEmpty { "未知歌手" },
                album = data.dStr("albumname") ?: "未知专辑",
                durationSec = data.dDouble("interval").toInt(),
                // QQ 只作榜单出处,不做音源:sourceId 留空,点播按优先级匹配
                source = Source.QOBUZ,
                sourceId = "",
                coverUrl = albummid?.let {
                    "https://y.gtimg.cn/music/photo_new/T002R300x300M000$it.jpg"
                },
                quality = "按音源优先级找歌",
                preferQobuz = true,
            )
        }
    }
}

// org.json 小工具(文件私有)
private fun JSONObject.dStr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val s = opt(key)?.toString() ?: return null
    return s.takeIf { it.isNotEmpty() }
}

private fun JSONObject.dDouble(key: String): Double = when (val v = opt(key)) {
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull() ?: 0.0
    else -> 0.0
}

private fun JSONArray.dObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }
