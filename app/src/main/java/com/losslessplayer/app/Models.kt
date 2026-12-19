package com.losslessplayer.app

enum class Source(val label: String) {
LOCAL("本地"), QOBUZ("Qobuz"), SUBSONIC("私人服务器"),
TIDAL("Tidal"), DEEZER("Deezer");
companion object {
// 换源兜底链:私人服务器/Qobuz 按音源优先级设置排,其后 Tidal、Deezer
fun fallbackOrder(priority: SourcePriority): List<Source> =
(priority.order + TIDAL + DEEZER).distinct()
}
}

/**
 * 播放页格式信息:格式/采样率/位深/比特率/文件大小/声道,
 * 能拿到多少显示多少(云端取流信息、本地探文件修正)。
 * 0/空表示未知,不生成对应标签。
 */
data class AudioFormatInfo(
val format: String = "",
val sampleRateHz: Int = 0,
val bitDepth: Int = 0,
val bitrateKbps: Int = 0,
val sizeBytes: Long = 0,
val channels: Int = 0,
) {
/** 小标签列表,如 [FLAC, 24bit, 192kHz, 4608kbps, 98.5MB] */
val tags: List<String> get() {
val out = mutableListOf<String>()
if (format.isNotBlank()) out += format
if (bitDepth > 0) out += "${bitDepth}bit"
if (sampleRateHz > 0) {
val khz = sampleRateHz / 1000.0
out += if (khz % 1.0 == 0.0) "%.0fkHz".format(khz)
else "%.1fkHz".format(khz)
}
if (bitrateKbps > 0) out += "${bitrateKbps}kbps"
if (channels > 0) out += when (channels) {
1 -> "单声道"
2 -> "立体声"
else -> "${channels}声道"
}
if (sizeBytes > 0) {
out += if (sizeBytes >= 1_048_576)
"%.1fMB".format(sizeBytes / 1_048_576.0)
else "%.0fKB".format(sizeBytes / 1024.0)
}
return out
}

/** 一行展示,如 "FLAC · 24bit · 192kHz";全未知为空串 */
val displayLine: String get() = tags.joinToString(" · ")

/** 用新信息补齐/覆盖旧信息(云端先有档位信息,缓存完探到真实文件再修正) */
fun merged(other: AudioFormatInfo): AudioFormatInfo = AudioFormatInfo(
format = other.format.ifBlank { format },
sampleRateHz = if (other.sampleRateHz > 0) other.sampleRateHz else sampleRateHz,
bitDepth = if (other.bitDepth > 0) other.bitDepth else bitDepth,
bitrateKbps = if (other.bitrateKbps > 0) other.bitrateKbps else bitrateKbps,
sizeBytes = if (other.sizeBytes > 0) other.sizeBytes else sizeBytes,
channels = if (other.channels > 0) other.channels else channels,
)
}

/** 音源优先级:私人服务器优先(默认)/ Qobuz 优先,搜索分区、榜单匹配、换源都跟随。 */
enum class SourcePriority(val label: String, val order: List<Source>) {
SUBSONIC_FIRST("私人服务器优先", listOf(Source.SUBSONIC, Source.QOBUZ)),
QOBUZ_FIRST("Qobuz 优先", listOf(Source.QOBUZ, Source.SUBSONIC)),
}

data class Track(
val title: String,
val artist: String,
val album: String = "未知专辑",
val durationSec: Int = 0,
val source: Source = Source.LOCAL,
val sourceId: String = "",
val extra: String = "",
val coverUrl: String? = null,
val localPath: String? = null,
val quality: String = "",
val vip: Boolean = false,
// 发现榜单歌:true 时点播不直连榜单出处,先按歌名+歌手按音源优先级
// 在私人服务器/Qobuz 里匹配,匹配不到/播不了再换另一家(同 iOS playChartTracks)
val preferQobuz: Boolean = false,
// 格式/采样率/位深/比特率/大小(播放页小标签)
val formatInfo: AudioFormatInfo = AudioFormatInfo(),
// 音源内歌手/专辑 id,进歌手页/专辑页免得再按名字解析一遍
val artistId: String = "",
val albumId: String = "",
) {
// 显示层兜底:任何来源歌名/歌手/专辑空白都不显示空白(解析层已兜,这是第二层)
val displayTitle: String get() = title.trim().ifEmpty {
localPath?.substringAfterLast('/')?.substringBeforeLast('.')?.trim().orEmpty()
}.ifEmpty { "未知歌曲" }
val displayArtist: String get() = artist.trim().ifEmpty { "未知歌手" }
val displayAlbum: String get() = album.trim().ifEmpty { "未知专辑" }
val id: String get() = if (source == Source.LOCAL) (localPath?: title) else "${source.name.lowercase()}:$sourceId"
val isCloud: Boolean get() = localPath == null
}

data class AlbumItem(
val id: String, val title: String, val artist: String,
val coverUrl: String? = null, val source: Source = Source.QOBUZ, val year: String = "",
)

data class ArtistItem(
val id: String, val name: String, val coverUrl: String? = null,
val source: Source = Source.QOBUZ, val albumCount: Int = 0,
)

data class PlaylistItem(
val id: String, val title: String, val coverUrl: String? = null,
val source: Source = Source.QOBUZ, val trackCount: Int = 0,
)

data class QSearch(
val tracks: List<Track> = emptyList(),
val albums: List<AlbumItem> = emptyList(),
val artists: List<ArtistItem> = emptyList(),
val playlists: List<PlaylistItem> = emptyList(),
)

data class DiscoverSection(
val title: String,
val subtitle: String,
val albums: List<AlbumItem> = emptyList(),
val playlists: List<PlaylistItem> = emptyList(),
val tracks: List<Track> = emptyList(),
)

enum class StreamMode { DOWNLOAD, CACHE, STREAM_ONLY}
enum class PlayMode { SEQUENTIAL, SHUFFLE, REPEAT_ONE}

fun formatTime(sec: Int): String {
val s = sec.coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60)
}

/** 繁简归一 + 相似度（移植 iOS nameScore 思路，简体映射只做常见字，够匹配用） */
object NameMatch {
private val t2s = mapOf(
'陳' to '陈','奕' to '奕','張' to '张','學' to '学','劉' to '刘','華' to '华','國' to '国',
'榮' to '荣','許' to '许','嵩' to '嵩','傑' to '杰','倫' to '伦','鄭' to '郑','鄧' to '邓',
'麗' to '丽','君' to '君','蘇' to '苏','楊' to '杨','黃' to '黄','趙' to '赵','吳' to '吴',
'周' to '周','林' to '林','俊' to '俊','蔡' to '蔡','依' to '依','孫' to '孙','燕' to '燕',
'姿' to '姿','蕭' to '萧','敬' to '敬','騰' to '腾','李' to '李','健' to '健','朴' to '朴',
'樹' to '树','汪' to '汪','峰' to '峰','韓' to '韩','紅' to '红','那' to '那','英' to '英',
'歡' to '欢','愛' to '爱','情' to '情','傷' to '伤','夢' to '梦','裡' to '里','這' to '这',
'麼' to '么','沒' to '没','還' to '还','聽' to '听','說' to '说','話' to '话','時' to '时',
'間' to '间','過' to '过','來' to '来','個' to '个','們' to '们','為' to '为','與' to '与',
'對' to '对','開' to '开','關' to '关','門' to '门','見' to '见','貝' to '贝','頁' to '页',
'風' to '风','飛' to '飞','馬' to '马','龍' to '龙','雲' to '云','電' to '电','話' to '话',
'樂' to '乐','歡' to '欢','觀' to '观','視' to '视','頻' to '频','網' to '网','絡' to '络',
)
fun norm(s: String): String = s.lowercase()
.map { t2s[it]?: it}.joinToString("")
.replace(Regex("[\\s\\-_/·・.,，。:：;；'\"()（）\\[\\]]"), "")
.replace(Regex("\\(live\\)|现场版|live版"), "")
fun score(title: String, artist: String, candTitle: String, candArtist: String): Int {
val t = norm(title); val ct = norm(candTitle)
val a = norm(artist); val ca = norm(candArtist)
var s = 0
if (t == ct) s += 6 else if (ct.contains(t) || t.contains(ct)) s += 3
if (a.isNotEmpty() && ca.isNotEmpty()) {
if (a == ca) s += 4 else if (ca.contains(a) || a.contains(ca)) s += 2
}
return s
}
fun best(title: String, artist: String, cands: List<Track>, minScore: Int = 6): Track? =
cands.map { it to score(title, artist, it.title, it.artist)}
.filter { it.second >= minScore}.maxByOrNull { it.second}?.first
}
