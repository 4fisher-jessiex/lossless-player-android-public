package com.losslessplayer.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 本地音乐库,移植 iOS LibraryManager.swift:
 * - 目录都在 getExternalFilesDir 下:Music(音乐库)/ Cache(边听边缓存)/ Covers(封面缓存)
 * - scan 递归扫 Music,MediaMetadataRetriever 读标签,文件名兜底拆「歌手 - 歌名」,
 *   内嵌封面落 Covers;Cache 文件夹不进库
 * - 已下载索引 source:id -> 本地路径,存 Music 上级的 .downloaded.json
 * 失败静默返回空/0/false,不抛。
 */
object Library {

    private val AUDIO_EXTENSIONS = setOf(
        "flac", "mp3", "m4a", "m4b", "aac", "wav", "aiff", "aif", "caf", "alac",
        "ogg", "oga", "opus", "ape", "wma", "dsf", "dff", "wv", "tta", "tak",
        "mka", "mp2", "amr", "3gp", "mp4", "mov", "mid", "midi",
    )

    private fun baseDir(context: Context): File =
        context.getExternalFilesDir(null) ?: context.filesDir

    fun musicDir(context: Context): File =
        File(baseDir(context), "Music").apply { mkdirs() }

    fun cacheDir(context: Context): File =
        File(baseDir(context), "Cache").apply { mkdirs() }

    fun coversDir(context: Context): File =
        File(baseDir(context), "Covers").apply { mkdirs() }

    /**
     * 扫描音乐库:递归 Music 下音频文件(排除名为 Cache 的文件夹),
     * 读标题/歌手/专辑/时长/音质,缺的用文件名兜底,按歌名排序。
     */
    suspend fun scan(context: Context): List<Track> = withContext(Dispatchers.IO) {
        val root = musicDir(context)
        val covers = coversDir(context)
        val files = mutableListOf<File>()
        runCatching {
            root.walkTopDown()
                .onEnter { dir -> dir == root || (dir.name != "Cache" && !dir.name.startsWith(".")) }
                .forEach { file ->
                    if (file.isFile && file.extension.lowercase() in AUDIO_EXTENSIONS) {
                        files += file
                    }
                }
        }
        // 逐文件兜底:某个文件标签解析抛 Error(OOM 等)只丢这一首,不连累启动
        files.mapNotNull { f -> runCatching { loadTrack(f, covers) }.getOrNull() }
            .sortedBy { it.title.lowercase() }
    }

    /**
     * SAF 导入:把选中的音频(和同名 .lrc)拷贝进 Music,同名覆盖。
     * 返回成功拷贝的文件数。
     */
    suspend fun importUris(context: Context, uris: List<Uri>): Int =
        withContext(Dispatchers.IO) {
            val dest = musicDir(context)
            var ok = 0
            for (uri in uris) {
                val name = runCatching {
                    DocumentFile.fromSingleUri(context, uri)?.name
                }.getOrNull()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in AUDIO_EXTENSIONS && ext != "lrc") continue
                val copied = runCatching {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: return@runCatching false
                    input.use { stream ->
                        File(dest, name).outputStream().use { out -> stream.copyTo(out) }
                    }
                    true
                }.getOrDefault(false)
                if (copied) ok++
            }
            ok
        }

    /** 删除本地歌文件 + 同名 .lrc,返回音频文件是否删掉 */
    fun delete(track: Track): Boolean {
        val file = track.localPath?.let { File(it) } ?: return false
        val parent = file.parentFile
        if (parent != null) {
            runCatching { File(parent, file.nameWithoutExtension + ".lrc").delete() }
        }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    fun cacheSize(context: Context): Long = runCatching {
        cacheDir(context).walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }.getOrDefault(0L)

    fun clearCache(context: Context) {
        runCatching {
            cacheDir(context).listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    // MARK: - 已下载索引(source:id -> 本地路径)

    private val indexLock = Any()

    private fun indexFile(context: Context): File =
        File(musicDir(context).parentFile ?: baseDir(context), ".downloaded.json")

    private fun indexKey(track: Track): String? =
        if (track.source == Source.LOCAL || track.sourceId.isEmpty()) null
        else "${track.source.name.lowercase()}:${track.sourceId}"

    private fun readIndex(context: Context): JSONObject = runCatching {
        val file = indexFile(context)
        val index = if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
        // 旧版索引里有已删除音源的键(netease:/qq:/kugou:/migu:/kuwo:),清掉防后续误用
        val validPrefixes = Source.values().map { it.name.lowercase() + ":" }
        val stale = index.keys().asSequence()
            .filter { k -> validPrefixes.none { k.startsWith(it) } }.toList()
        stale.forEach { index.remove(it) }
        index
    }.getOrDefault(JSONObject())

    /** 这首云端歌已下载的本地路径;没下载/文件已不在返回 null */
    fun downloadedPath(context: Context, track: Track): String? {
        val key = indexKey(track) ?: return null
        val path = synchronized(indexLock) {
            readIndex(context).optString(key).takeIf { it.isNotEmpty() }
        } ?: return null
        return path.takeIf { File(it).isFile }
    }

    fun markDownloaded(context: Context, track: Track, path: String) {
        val key = indexKey(track) ?: return
        synchronized(indexLock) {
            runCatching {
                val index = readIndex(context)
                index.put(key, path)
                indexFile(context).writeText(index.toString(), Charsets.UTF_8)
            }
        }
    }

    fun isDownloaded(context: Context, track: Track): Boolean =
        downloadedPath(context, track) != null

    // MARK: - 标签解析

    private fun loadTrack(file: File, covers: File): Track {
        val ext = file.extension.lowercase()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var durationSec = 0
        var quality = ext.uppercase()
        var embeddedCover: ByteArray? = null

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                    ?.takeIf { it.isNotBlank() }
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.takeIf { it.isNotBlank() }
            durationSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L).let { (it / 1000).toInt() }
            embeddedCover = runCatching { retriever.embeddedPicture }.getOrNull()

            // 音质文字:无损带位深/采样率(API 31+ 才有),有损带码率
            val bitrateKbps = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L) / 1000
            if (ext in LOSSLESS_EXTENSIONS) {
                if (Build.VERSION.SDK_INT >= 31) {
                    val bits = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE
                    )?.toIntOrNull() ?: 0
                    val sampleRate = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_SAMPLERATE
                    )?.toIntOrNull() ?: 0
                    if (sampleRate > 0) {
                        val khz = sampleRate / 1000.0
                        val khzText = if (khz % 1.0 == 0.0) "%.0f".format(khz)
                        else "%.1f".format(khz)
                        quality = buildString {
                            append(ext.uppercase())
                            if (bits > 0) append(" ${bits}bit")
                            append("/${khzText}kHz")
                        }
                    }
                }
            } else if (bitrateKbps > 0) {
                quality = "${ext.uppercase()} ${bitrateKbps}k"
            }
        } catch (e: Throwable) {
            // 标签读不了(格式怪/文件损坏/内嵌封面过大 OOM)就靠文件名兜底,歌照样进库
        } finally {
            runCatching { retriever.release() }
        }

        // 文件名兜底:「01 - 許嵩 - 想象之中」/「許嵩 - 想象之中」
        if (title == null || artist == null) {
            val (parsedTitle, parsedArtist) = parseFileName(file.nameWithoutExtension)
            if (title == null) title = parsedTitle
            if (artist == null) artist = parsedArtist
        }

        val track = Track(
            title = title ?: file.nameWithoutExtension,
            artist = artist ?: "未知歌手",
            album = album ?: "未知专辑",
            durationSec = durationSec,
            source = Source.LOCAL,
            localPath = file.absolutePath,
            quality = quality,
        )

        // 封面:已有缓存文件优先;否则内嵌封面落 Covers,coverUrl 指向本地文件
        val cachedCover = Matcher.coverFileFor(track, covers)
        val coverPath = when {
            cachedCover != null -> cachedCover.absolutePath
            embeddedCover != null && embeddedCover.isNotEmpty() -> {
                val target = File(covers, Matcher.safeBaseName(track) + ".jpg")
                if (runCatching { target.writeBytes(embeddedCover) }.isSuccess) {
                    target.absolutePath
                } else null
            }
            else -> null
        }
        return track.copy(coverUrl = coverPath)
    }

    /** 拆文件名:去掉开头的曲目号,剩下「歌手 - 歌名」两段则拆开 */
    private fun parseFileName(name: String): Pair<String?, String?> {
        var parts = name.split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
        // 第一段是纯数字/曲目号(如 01、1、01.)就丢掉
        if (parts.size > 1 && parts.first().all { it.isDigit() || it == '.' }) {
            parts = parts.drop(1)
        }
        return when (parts.size) {
            0 -> null to null
            1 -> parts[0] to null
            // 歌名里可能还有「 - 」,只拆第一段作歌手,其余拼回歌名
            else -> parts.drop(1).joinToString(" - ") to parts[0]
        }
    }

    private val LOSSLESS_EXTENSIONS = setOf("flac", "wav", "aiff", "aif", "alac", "ape")
}
