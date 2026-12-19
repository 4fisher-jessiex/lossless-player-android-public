package com.losslessplayer.app

import android.content.Context
import android.database.ContentObserver
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * 本地音乐库,移植 iOS LibraryManager.swift:
 * - 目录都在 getExternalFilesDir 下:Music(音乐库)/ Cache(边听边缓存)/ Covers(封面缓存)
 * - scan 递归扫 Music,MediaMetadataRetriever 读标签,文件名兜底拆「歌手 - 歌名」,
 *   内嵌封面落 Covers;Cache 文件夹不进库
 * - 已下载索引 source:id -> 本地路径,存 Music 上级的 .downloaded.json
 * - 自动扫描:startAutoScan 后启动即扫一遍,并监听 Music 目录(FileObserver,含子目录)
 *   与 MediaStore 音频变化,防抖 800ms 后重扫;文件指纹(大小+修改时间)没变的歌
 *   跳过标签解析直接复用,整库指纹没变连列表都不重建、不通知。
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

    // MARK: - 扫描(指纹缓存)

    private val scanLock = Any()
    /** path -> (指纹, 已解析 Track);指纹没变跳过标签解析 */
    private var cachedByPath: Map<String, Pair<String, Track>> = emptyMap()
    private var cachedSignature: String? = null
    private var cachedList: List<Track> = emptyList()

    private val _localTracks = MutableStateFlow<List<Track>>(emptyList())

    /** 最近一次扫描的本地曲目(自动扫描/手动 scan 都更新),UI 可直接订阅。 */
    val localTracks: StateFlow<List<Track>> = _localTracks

    /**
     * 扫描音乐库:递归 Music 下音频文件(排除 Cache 文件夹、隐藏目录、.part 半成品),
     * 读标题/歌手/专辑/时长/格式,缺的用文件名兜底,按歌名排序。
     * 指纹(文件大小+修改时间)没变的歌复用上次解析结果,不重复读标签。
     */
    suspend fun scan(context: Context): List<Track> = withContext(Dispatchers.IO) {
        synchronized(scanLock) {
            val root = musicDir(context)
            val covers = coversDir(context)
            val cache = cacheDir(context)
            val files = mutableListOf<File>()
            runCatching {
                root.walkTopDown()
                    .onEnter { dir ->
                        dir == root || (dir != cache && dir.name != "Cache" &&
                            !dir.name.startsWith("."))
                    }
                    .forEach { file ->
                        if (file.isFile && !file.name.endsWith(".part") &&
                            file.extension.lowercase() in AUDIO_EXTENSIONS
                        ) {
                            files += file
                        }
                    }
            }
            val fingerprints = files.associate { f ->
                f.absolutePath to "${f.length()}:${f.lastModified()}"
            }
            val signature = fingerprints.entries.sortedBy { it.key }
                .joinToString("|") { "${it.key}=${it.value}" }
            if (signature == cachedSignature) {
                _localTracks.value = cachedList
                return@synchronized cachedList
            }
            val nextCache = HashMap<String, Pair<String, Track>>()
            val tracks = files.mapNotNull { f ->
                val fp = fingerprints[f.absolutePath] ?: return@mapNotNull null
                val hit = cachedByPath[f.absolutePath]?.takeIf { it.first == fp }
                val track = if (hit != null) {
                    // 指纹没变复用解析结果;但封面可能后补的,顺手对一下
                    val coverNow = Matcher.coverFileFor(hit.second, covers)?.absolutePath
                    if (coverNow != null && coverNow != hit.second.coverUrl) {
                        hit.second.copy(coverUrl = coverNow)
                    } else hit.second
                } else {
                    // 逐文件兜底:某个文件标签解析抛 Error(OOM 等)只丢这一首
                    runCatching { loadTrack(f, covers) }.getOrNull()
                }
                if (track != null) nextCache[f.absolutePath] = fp to track
                track
            }.sortedBy { it.title.lowercase() }
            cachedByPath = nextCache
            cachedSignature = signature
            cachedList = tracks
            _localTracks.value = tracks
            tracks
        }
    }

    // MARK: - 自动扫描(启动扫描 + 目录/MediaStore 监听 + 防抖)

    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var autoContext: Context? = null
    @Volatile private var onAutoChanged: ((List<Track>) -> Unit)? = null
    @Volatile private var pendingForceNotify = false
    private var debounceRunnable: Runnable? = null
    private var lastNotifiedSignature: String? = null
    private var fileObservers: List<FileObserver> = emptyList()
    private var observedDirs: Set<String> = emptySet()
    private var contentObserver: ContentObserver? = null

    /**
     * 启动自动扫描:立刻扫一遍,之后 Music 目录有文件增删改(下载落库、导入、
     * 外部拷贝进来)或 MediaStore 音频变化时防抖重扫,列表真变了才回调 onChanged。
     * 重复调用只更新回调,不重复注册监听。PlayerEngine 初始化时已调用。
     */
    fun startAutoScan(context: Context, onChanged: ((List<Track>) -> Unit)? = null) {
        if (autoContext != null) {
            if (onChanged != null) onAutoChanged = onChanged
            return
        }
        val ctx = context.applicationContext
        autoContext = ctx
        onAutoChanged = onChanged
        runCatching { refreshFileObservers(ctx) }
        runCatching {
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) = scheduleRescan()
            }
            ctx.contentResolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
            runCatching {
                ctx.contentResolver.registerContentObserver(
                    MediaStore.Audio.Media.INTERNAL_CONTENT_URI, true, observer)
            }
            contentObserver = observer
        }
        scheduleRescan(delayMs = 0, force = true)
        AppLog.log("曲库", "本地自动扫描已启动(目录+MediaStore 监听)")
    }

    fun stopAutoScan() {
        val ctx = autoContext
        autoContext = null
        onAutoChanged = null
        lastNotifiedSignature = null
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        debounceRunnable = null
        fileObservers.forEach { runCatching { it.stopWatching() } }
        fileObservers = emptyList()
        observedDirs = emptySet()
        contentObserver?.let { obs ->
            runCatching { ctx?.contentResolver?.unregisterContentObserver(obs) }
        }
        contentObserver = null
    }

    /** 防抖重扫:800ms 内多次文件事件只扫一次(下载写 .part 不触发,改名落库才触发)。 */
    private fun scheduleRescan(delayMs: Long = 800, force: Boolean = false) {
        if (autoContext == null) return
        if (force) pendingForceNotify = true
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            autoScope.launch { rescanAndNotify() }
        }
        debounceRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private suspend fun rescanAndNotify() {
        val ctx = autoContext ?: return
        val list = runCatching { scan(ctx) }.getOrDefault(emptyList())
        runCatching { refreshFileObservers(ctx) } // 新建的子目录也要纳入监听
        val signature = synchronized(scanLock) { cachedSignature }
        val force = pendingForceNotify
        pendingForceNotify = false
        if (force || signature != lastNotifiedSignature) {
            lastNotifiedSignature = signature
            AppLog.log("曲库", "自动扫描完成:本地 ${list.size} 首")
            mainHandler.post { runCatching { onAutoChanged?.invoke(list) } }
        }
    }

    /** Music 及子目录各挂一个 FileObserver(排除 Cache/隐藏目录);目录集合没变不重挂。 */
    private fun refreshFileObservers(context: Context) {
        val root = musicDir(context)
        val cache = cacheDir(context)
        val dirs = mutableListOf(root)
        runCatching {
            root.walkTopDown()
                .onEnter { dir ->
                    dir == root || (dir != cache && dir.name != "Cache" &&
                        !dir.name.startsWith("."))
                }
                .forEach { if (it.isDirectory && it != root) dirs += it }
        }
        val dirPaths = dirs.map { it.absolutePath }.toSet()
        if (dirPaths == observedDirs && fileObservers.isNotEmpty()) return
        fileObservers.forEach { runCatching { it.stopWatching() } }
        val mask = FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO or
            FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or
            FileObserver.MOVE_SELF
        fileObservers = dirs.map { dir ->
            // 用 String 路径构造器兼容 minSdk 26(File 构造器要 API 29)
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null && (path.endsWith(".part") ||
                            path.startsWith("."))
                    ) return
                    scheduleRescan()
                }
            }.apply { startWatching() }
        }
        observedDirs = dirPaths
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
            if (ok > 0) scheduleRescan(delayMs = 300, force = true)
            ok
        }

    /** 删除本地歌文件 + 同名 .lrc,返回音频文件是否删掉 */
    fun delete(track: Track): Boolean {
        val file = track.localPath?.let { File(it) } ?: return false
        val parent = file.parentFile
        if (parent != null) {
            runCatching { File(parent, file.nameWithoutExtension + ".lrc").delete() }
        }
        val ok = runCatching { file.delete() }.getOrDefault(false)
        if (ok) scheduleRescan(delayMs = 300, force = true)
        return ok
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
        scheduleRescan(delayMs = 300, force = true)
    }

    fun isDownloaded(context: Context, track: Track): Boolean =
        downloadedPath(context, track) != null

    // MARK: - 格式探测(本地文件 -> AudioFormatInfo,播放引擎/UI 共用)

    /**
     * 探测本地音频格式:FLAC 读 STREAMINFO(采样率/位深/声道最准),
     * 其余走 MediaExtractor 音轨格式 + MediaMetadataRetriever 码率兜底。
     * 文件不存在返回 null;探不到的字段填 0(未知)。
     */
    fun probeFormatInfo(file: File, durationSec: Int = 0): AudioFormatInfo? {
        if (!file.isFile || file.length() <= 0) return null
        val ext = file.extension.lowercase()
        var format = ext.uppercase()
        var sampleRateHz = 0
        var bitDepth = 0
        var bitrateKbps = 0
        var channels = 0
        var duration = durationSec

        // FLAC STREAMINFO:采样率/位深/声道直接读文件头,不依赖解码器
        if (ext == "flac") {
            runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val head = ByteArray(42)
                    val n = raf.read(head)
                    if (n >= 42 && String(head, 0, 4, Charsets.US_ASCII) == "fLaC") {
                        // STREAMINFO 数据从偏移 8 起,打包字段在数据内偏移 10..17
                        fun b(i: Int) = head[8 + i].toInt() and 0xFF
                        sampleRateHz = (b(10) shl 12) or (b(11) shl 4) or (b(12) shr 4)
                        channels = ((b(12) shr 1) and 0x07) + 1
                        bitDepth = (((b(12) and 0x01) shl 4) or (b(13) shr 4)) + 1
                        format = "FLAC"
                    }
                }
            }
        }

        // MediaExtractor 音轨:采样率/声道/码率/PCM 位深
        runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = runCatching { fmt.getString(MediaFormat.KEY_MIME) }
                        .getOrNull() ?: continue
                    if (!mime.startsWith("audio/")) continue
                    if (sampleRateHz <= 0) sampleRateHz = runCatching {
                        fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }.getOrDefault(0)
                    if (channels <= 0) channels = runCatching {
                        fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }.getOrDefault(0)
                    if (bitrateKbps <= 0) bitrateKbps = runCatching {
                        fmt.getInteger(MediaFormat.KEY_BIT_RATE) / 1000
                    }.getOrDefault(0)
                    if (bitDepth <= 0) {
                        // AudioFormat PCM 编码:2=16bit 3=8bit 4=float 21=24bit 22=32bit
                        bitDepth = when (runCatching {
                            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrDefault(0)) {
                            2 -> 16; 3 -> 8; 21 -> 24; 22 -> 32; else -> 0
                        }
                    }
                    if (format.isBlank()) format = mime.substringAfter('/').uppercase()
                    break
                }
            } finally {
                runCatching { extractor.release() }
            }
        }

        // Retriever 兜底:码率/时长,API 31+ 位深/采样率
        if (bitrateKbps <= 0 || duration <= 0 ||
            (ext in LOSSLESS_EXTENSIONS && (bitDepth <= 0 || sampleRateHz <= 0))
        ) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                if (bitrateKbps <= 0) {
                    bitrateKbps = ((retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_BITRATE
                    )?.toLongOrNull() ?: 0L) / 1000).toInt()
                }
                if (duration <= 0) {
                    duration = ((retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L) / 1000).toInt()
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    if (bitDepth <= 0) bitDepth = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE
                    )?.toIntOrNull() ?: 0
                    if (sampleRateHz <= 0) sampleRateHz = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_SAMPLERATE
                    )?.toIntOrNull() ?: 0
                }
            } catch (e: Throwable) {
                // 探不到就用已有字段,不抛
            } finally {
                runCatching { retriever.release() }
            }
        }

        if (bitrateKbps <= 0 && duration > 0) {
            bitrateKbps = (file.length() * 8 / duration / 1000).toInt()
        }
        return AudioFormatInfo(
            format = format,
            sampleRateHz = sampleRateHz,
            bitDepth = bitDepth,
            bitrateKbps = bitrateKbps,
            sizeBytes = file.length(),
            channels = channels,
        )
    }

    /** 音质小标签文字:无损「FLAC 24bit/192kHz」,有损「MP3 320k」,探不到退扩展名。 */
    fun qualityText(info: AudioFormatInfo?, ext: String): String {
        val format = (info?.format?.takeIf { it.isNotBlank() } ?: ext.uppercase())
        val sampleRate = info?.sampleRateHz ?: 0
        val bits = info?.bitDepth ?: 0
        val bitrate = info?.bitrateKbps ?: 0
        return when {
            ext.lowercase() in LOSSLESS_EXTENSIONS && sampleRate > 0 -> {
                val khz = sampleRate / 1000.0
                val khzText = if (khz % 1.0 == 0.0) "%.0f".format(khz)
                else "%.1f".format(khz)
                buildString {
                    append(format)
                    if (bits > 0) append(" ${bits}bit")
                    append("/${khzText}kHz")
                }
            }
            bitrate > 0 && ext.lowercase() !in LOSSLESS_EXTENSIONS ->
                "$format ${bitrate}k"
            else -> format
        }
    }

    // MARK: - 标签解析

    private fun loadTrack(file: File, covers: File): Track {
        val ext = file.extension.lowercase()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var durationSec = 0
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

        val formatInfo = runCatching { probeFormatInfo(file, durationSec) }.getOrNull()
        val track = Track(
            title = title ?: file.nameWithoutExtension,
            artist = artist ?: "未知歌手",
            album = album ?: "未知专辑",
            durationSec = durationSec,
            source = Source.LOCAL,
            localPath = file.absolutePath,
            quality = qualityText(formatInfo, ext),
            formatInfo = formatInfo ?: AudioFormatInfo(),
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
