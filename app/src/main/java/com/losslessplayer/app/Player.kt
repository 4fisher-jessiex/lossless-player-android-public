package com.losslessplayer.app

import android.content.Context
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import android.util.Xml

/**
 * 播放引擎 + 后台服务,同步 iOS PlayerEngine/MultiSource:
 * - 四音源(私人服务器/Qobuz 按优先级,其后 Tidal/Deezer)边听边缓存:
 *   默认边听边缓存,下载写 .part,写到约 5%(下限 192KB/上限 768KB,未知 512KB)
 *   就用自定义 DataSource 读增长中的文件起播;3 秒没到阈值且有直链时直链流兜底
 *   (Deezer 解密流/DASH/HLS 拼接无直链,等缓存);下完切本地文件续播位置。
 *   纯流模式直链直接流播不落盘,Deezer/DASH/HLS 下到临时目录不进库不进缓存索引;
 *   下载模式进音乐库并记已下载索引。
 * - Tidal DASH 解析 MPD(SegmentTemplate/Timeline/List/Base)拼 init+分段,
 *   HLS 解析 m3u8 拼 init+分段,Deezer Range 分段并行边下边解密;
 *   分段都是起播前 3 路盯前段、过阈值放开 8 路,按序写 .part。
 *   (ExoPlayer 原生解 FLAC-in-MP4 fMP4,拼接文件直接喂增长文件,不抽帧;
 *    HLS 不用 HlsMediaSource 而是同 iOS 拼接,因此不需要 media3-exoplayer-hls 依赖。)
 * - 衔接预缓存:下一首预决定(随机也提前抽好),当前起播且缓存不忙
 *   (或剩 ≤45 秒)才预缓存下一首,不抢当前;切歌直接用已缓存/预加载的。
 * - 换源兜底链按音源优先级+Tidal+Deezer;试听片段/播不了自动换源;全程 AppLog。
 * - 格式信息:云端用 StreamPlan.formatInfo,本地/下完用 Library.probeFormatInfo
 *   探测,经 currentFormat StateFlow 暴露给 UI,同时回填当前 Track.formatInfo。
 *
 * 架构取舍(ExoPlayer 与 MediaSessionService 的关系):
 * - PlayerEngine 持有唯一的 ExoPlayer(放在 [PlayerHolder] 里共享),所有播放逻辑
 *   直接操作这个 player,audioSessionId 也能直接拿到。
 * - PlaybackService 只做 MediaSession 宿主:取 PlayerHolder 里的同一个 player
 *   包一层 MediaSession,Media3 据此自动发媒体通知、处理锁屏/耳机按键。
 * - 队列/模式等状态放在 companion 的 Shared 里共享,Activity 重建不丢。
 *
 * 注意:构造 PlayerEngine 必须在主线程(ExoPlayer 要求),MainActivity.onCreate 里建即可。
 */
internal object PlayerHolder {
    @Volatile var player: ExoPlayer? = null
    @Volatile var engineAlive: Boolean = false
}

class PlayerEngine(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val current: StateFlow<Track?> = Shared.current
    val isPlaying: StateFlow<Boolean> = Shared.isPlaying
    val positionMs: StateFlow<Long> = Shared.positionMs
    val durationMs: StateFlow<Long> = Shared.durationMs
    val queue: StateFlow<List<Track>> = Shared.queue
    val queueIndex: StateFlow<Int> = Shared.queueIndex
    val playMode: StateFlow<PlayMode> = Shared.playMode
    val streamMode: StateFlow<StreamMode> = Shared.streamMode
    val sourcePriority: StateFlow<SourcePriority> = Shared.sourcePriority
    val statusText: StateFlow<String> = Shared.statusText
    val cacheProgress: StateFlow<Float> = Shared.cacheProgress

    /** 当前曲目格式信息(格式/采样率/位深/比特率/大小/声道),UI 小标签用。 */
    val currentFormat: StateFlow<AudioFormatInfo?> = Shared.currentFormat

    /** 下载进库 / 删歌等导致本地库变化时回调,UI 借此刷新列表。 */
    var onLibraryChanged: (() -> Unit)? = null
        set(value) { field = value; Shared.onLibraryChanged = value }

    init {
        Shared.appContext = appContext
        if (!Shared.initialized) {
            Shared.initialized = true
            // 旧版持久化数据兼容:枚举值已不存在(valueOf 抛)/类型不符时用默认值并清键
            Shared.playMode.value = runCatching {
                PlayMode.valueOf(prefs.getString(KEY_PLAY_MODE, PlayMode.SEQUENTIAL.name)!!)
            }.getOrElse {
                runCatching { prefs.edit().remove(KEY_PLAY_MODE).apply() }
                PlayMode.SEQUENTIAL
            }
            // 边听模式默认边听边缓存(同 iOS);用户存过的值照旧尊重
            Shared.streamMode.value = runCatching {
                StreamMode.valueOf(prefs.getString(KEY_STREAM_MODE, StreamMode.CACHE.name)!!)
            }.getOrElse {
                runCatching { prefs.edit().remove(KEY_STREAM_MODE).apply() }
                StreamMode.CACHE
            }
            Shared.sourcePriority.value = runCatching {
                SourcePriority.valueOf(
                    prefs.getString(KEY_SOURCE_PRIORITY, SourcePriority.SUBSONIC_FIRST.name)!!)
            }.getOrElse {
                runCatching { prefs.edit().remove(KEY_SOURCE_PRIORITY).apply() }
                SourcePriority.SUBSONIC_FIRST
            }
            for (i in 0 until EQ_BANDS) {
                Shared.eqLevels[i] =
                    runCatching { prefs.getInt(KEY_EQ + i, 0) }.getOrDefault(0).toShort()
            }
        }
        PlayerHolder.engineAlive = true
        // Tidal/Deezer 服务初始化(读各自凭证;没填 isConfigured=false,换源自动跳过)
        runCatching { TidalService.init(appContext) }
        runCatching { DeezerService.init(appContext) }
        // 本地自动扫描:启动扫一遍 + 目录/MediaStore 监听,变了借 onLibraryChanged 刷新 UI
        runCatching {
            Library.startAutoScan(appContext) { Shared.onLibraryChanged?.invoke() }
        }
        // 不在启动时建 ExoPlayer/EQ:推迟到首次播放,初始化异常不连累打开 App。
        startPositionLoop()
    }

    // ------------------------------------------------------------------ 对外控制

    fun play(tracks: List<Track>, index: Int) {
        if (tracks.isEmpty()) return
        val idx = index.coerceIn(0, tracks.lastIndex)
        Shared.queue.value = tracks
        Shared.queueIndex.value = idx
        Shared.shuffleHistory.clear()
        Shared.consecutiveFailures = 0
        Shared.plannedNextIndex = -1
        Shared.plannedNextTrackId = null
        loadCurrent()
    }

    fun toggle() {
        val player = ensurePlayer()
        if (Shared.current.value == null) return
        ensureService()
        when {
            player.playbackState == Player.STATE_ENDED -> {
                player.seekTo(0); player.playWhenReady = true
            }
            player.playbackState == Player.STATE_IDLE -> loadCurrent()
            else -> player.playWhenReady = !player.playWhenReady
        }
    }

    fun next() = advance(manual = true)

    fun previous() {
        val player = ensurePlayer()
        if (player.currentPosition > 3_000) { player.seekTo(0); return }
        val q = Shared.queue.value
        if (q.isEmpty()) return
        if (Shared.playMode.value == PlayMode.SHUFFLE && Shared.shuffleHistory.isNotEmpty()) {
            Shared.queueIndex.value = Shared.shuffleHistory.removeLast()
                .coerceIn(0, q.lastIndex)
            loadCurrent()
            return
        }
        val idx = Shared.queueIndex.value - 1
        if (idx >= 0) { Shared.queueIndex.value = idx; loadCurrent() }
        else player.seekTo(0)
    }

    fun seekTo(ms: Long) {
        val player = PlayerHolder.player ?: return
        val dur = Shared.durationMs.value
        player.seekTo(if (dur > 0) ms.coerceIn(0, dur) else ms.coerceAtLeast(0))
        Shared.positionMs.value = player.currentPosition
        // seek 到还没缓存到的位置:DataSource 会等下载写到那里,先给缓冲提示
        if (Shared.playingViaFeed && Shared.currentDownload?.feed?.isFinished == false) {
            Shared.statusText.value = "缓冲中…"
        }
    }

    fun setPlayMode(m: PlayMode) {
        Shared.playMode.value = m
        prefs.edit().putString(KEY_PLAY_MODE, m.name).apply()
        Shared.plannedNextIndex = -1
        Shared.plannedNextTrackId = null
        evaluatePrefetch()
    }

    fun setStreamMode(m: StreamMode) {
        Shared.streamMode.value = m
        prefs.edit().putString(KEY_STREAM_MODE, m.name).apply()
    }

    /** 音源优先级:搜索分区、榜单匹配、换源兜底都跟随,立即生效。 */
    fun setSourcePriority(p: SourcePriority) {
        Shared.sourcePriority.value = p
        prefs.edit().putString(KEY_SOURCE_PRIORITY, p.name).apply()
    }

    fun moveQueue(from: Int, to: Int) {
        val q = Shared.queue.value.toMutableList()
        if (from !in q.indices || to !in q.indices || from == to) return
        val item = q.removeAt(from)
        q.add(to, item)
        Shared.queue.value = q
        val cur = Shared.queueIndex.value
        Shared.queueIndex.value = when {
            cur == from -> to
            from < cur && to >= cur -> cur - 1
            from > cur && to <= cur -> cur + 1
            else -> cur
        }
        Shared.plannedNextIndex = -1
        Shared.plannedNextTrackId = null
        evaluatePrefetch()
    }

    fun removeFromQueue(index: Int) {
        val q = Shared.queue.value.toMutableList()
        if (index !in q.indices) return
        val wasPlaying = PlayerHolder.player?.playWhenReady == true
        q.removeAt(index)
        Shared.queue.value = q
        Shared.plannedNextIndex = -1
        Shared.plannedNextTrackId = null
        val cur = Shared.queueIndex.value
        when {
            q.isEmpty() -> {
                Shared.queueIndex.value = -1
                Shared.current.value = null
                Shared.currentFormat.value = null
                cancelCurrentDownload()
                cancelPrefetch()
                PlayerHolder.player?.stop()
                Shared.isPlaying.value = false
                Shared.statusText.value = ""
            }
            index < cur -> Shared.queueIndex.value = cur - 1
            index == cur -> {
                Shared.queueIndex.value = index.coerceAtMost(q.lastIndex)
                if (wasPlaying) loadCurrent() else {
                    PlayerHolder.player?.stop()
                    Shared.current.value = q[Shared.queueIndex.value]
                    Shared.positionMs.value = 0
                }
            }
        }
        evaluatePrefetch()
    }

    /**
     * 手动下载进音乐库(始终进库,不受边听模式影响;四音源都支持,
     * Tidal DASH/HLS 拼接、Deezer 解密落盘)。已下载直接返回 true。
     */
    suspend fun downloadOnly(track: Track): Boolean {
        if (track.localPath != null && File(track.localPath).exists()) return true
        Library.downloadedPath(appContext, track)?.let { return true }
        // 先试原音源,拿不到就按兜底链(优先级+Tidal+Deezer)找同名同歌手版本
        val tried = mutableSetOf<Source>()
        var candidate: Track? =
            if (track.sourceId.isNotBlank() && !track.preferQobuz) track else null
        while (true) {
            if (candidate == null) {
                candidate = findFallback(track, tried) ?: return false
            }
            val cand = candidate ?: continue
            tried += cand.source
            val plan = resolvePlan(cand)
            if (plan != null) {
                // 正边听边下载同一首进库:等那份下完,不重复下、不撞 .part
                val existing = listOfNotNull(
                    Shared.currentDownload, Shared.prefetchDownload,
                ).firstOrNull {
                    it.track.id == cand.id && it.mode == StreamMode.DOWNLOAD
                }
                val active = existing ?: startDownload(
                    cand, plan, StreamMode.DOWNLOAD, isPrefetch = false)
                val path = runCatching { active.deferred.await() }.getOrNull()
                if (path != null) {
                    Library.markDownloaded(appContext, cand, path)
                    if (cand.id != track.id) {
                        Library.markDownloaded(appContext, track, path)
                    }
                    fetchLyricsToFile(cand, path)
                    Shared.onLibraryChanged?.invoke()
                    AppLog.log("下载", "手动下载完成「${cand.title}」音源=${cand.source.label}")
                    return true
                }
            }
            candidate = null
        }
    }

    // ------------------------------------------------------------------ EQ

    /** band 0..4（60/230/910/3.6k/14k Hz），levelMb 毫贝（100 = 1dB），内部夹到设备范围。 */
    fun setEqBand(band: Int, levelMb: Short) {
        if (band !in 0 until EQ_BANDS) return
        Shared.eqLevels[band] = levelMb
        prefs.edit().putInt(KEY_EQ + band, levelMb.toInt()).apply()
        applyEqBand(band)
    }

    fun eqBandLevel(band: Int): Short =
        if (band in 0 until EQ_BANDS) Shared.eqLevels[band] else 0

    fun release() {
        Shared.loadJob?.cancel()
        Shared.watchdogJob?.cancel()
        Shared.positionJob?.cancel()
        cancelCurrentDownload()
        cancelPrefetch()
        runCatching { Library.stopAutoScan() }
        runCatching { Shared.equalizer?.release() }
        Shared.equalizer = null
        PlayerHolder.player?.let { p ->
            runCatching { p.removeListener(listener) }
            runCatching { p.release() }
        }
        PlayerHolder.player = null
        PlayerHolder.engineAlive = false
        Shared.listenerAttached = false
        Shared.initialized = false
        runCatching { appContext.stopService(Intent(appContext, PlaybackService::class.java)) }
    }

    // ------------------------------------------------------------------ 播放核心

    private fun loadCurrent() {
        val q = Shared.queue.value
        val idx = Shared.queueIndex.value
        if (idx !in q.indices) return
        val track = q[idx]
        Shared.current.value = track
        Shared.currentFormat.value = track.formatInfo
        Shared.positionMs.value = 0
        Shared.durationMs.value = track.durationSec * 1000L
        Shared.cacheProgress.value = -1f
        Shared.statusText.value = ""
        Shared.watchdogJob?.cancel()
        Shared.fallbackActive = false
        Shared.playingViaFeed = false
        Shared.streamFallbackActive = false
        Shared.waitingActive = null
        Shared.feedRestarts = 0
        // 上一首的边听下载:正是这首就保留续用(重播/切回),否则取消不抢带宽
        if (Shared.currentDownload?.track?.id != track.id) cancelCurrentDownload()
        // 预缓存的正是这首:已启动的下载留着在 resolveAndPlay 里接管,
        // 还在匹配/取流阶段的取消(当前歌自己走 resolve,不重复下撞 .part);
        // 是别的歌:点播抢占整体取消
        if (Shared.prefetchForTrackId != null && Shared.prefetchForTrackId != track.id) {
            cancelPrefetch()
        } else {
            Shared.prefetchJob?.cancel()
            Shared.prefetchJob = null
        }
        val gen = ++Shared.generation
        ensureService()
        AppLog.log("播放", "切歌 ${idx + 1}/${q.size}「${track.title}」- ${track.artist} " +
            "音源=${track.source.label} 模式=${Shared.streamMode.value}")
        // 切歌即自动补歌词(原音源→LRCLIB→网易云→QQ,缓存本地),不等打开歌词页
        triggerLyricsAuto(track)
        plannedNextIndex() // 随机模式提前抽好下一首,衔接预缓存靠它
        Shared.loadJob?.cancel()
        Shared.loadJob = Shared.scope.launch {
            if (track.preferQobuz) {
                // 发现榜单歌(榜单只作列表):转成待匹配曲目(sourceId 留空),
                // resolveAndPlay 见空 id 直接走 fallback(),按兜底链
                // 优先级+Tidal+Deezer 依次匹配,匹配不到/播不了换下一家(同 iOS)。
                val pending = track.copy(
                    source = Shared.sourcePriority.value.order.first(),
                    sourceId = "", extra = "",
                    quality = "", vip = false, localPath = null,
                )
                resolveAndPlay(pending, pending, gen, emptySet())
            } else {
                val tried = if (track.sourceId.isBlank()) emptySet() else setOf(track.source)
                resolveAndPlay(track, track, gen, tried)
            }
        }
    }

    /**
     * 解析并播放一首。original 是队列里的原曲(换源时用它的歌名/歌手匹配),
     * track 是当前尝试的版本(可能是换源后的),tried 是已试过的音源。
     */
    private suspend fun resolveAndPlay(
        original: Track, track: Track, gen: Int, tried: Set<Source>,
    ) {
        if (gen != Shared.generation) return
        Shared.fallbackActive = false
        Shared.attemptOriginal = original
        Shared.attemptTried = tried
        Shared.current.value = track
        if (track.formatInfo != null) Shared.currentFormat.value = track.formatInfo

        // 1) 本地文件 / 已下载进库
        val local = track.localPath?.takeIf { File(it).exists() }
            ?: Library.downloadedPath(appContext, track)
        if (local != null) {
            val t = if (track.localPath == local) track else track.copy(localPath = local)
            replaceQueueEntry(t)
            Shared.current.value = t
            Shared.cacheProgress.value = 1f
            AppLog.log("播放", "本地已有文件,直接播本地 ${File(local).name}")
            playUri(Uri.fromFile(File(local)), t, gen)
            probeAndUpdateFormat(t, File(local))
            evaluatePrefetch()
            return
        }
        // 2) 边听边缓存留下的缓存文件
        cacheFileExisting(track)?.let { f ->
            Shared.cacheProgress.value = 1f
            AppLog.log("播放", "命中边听缓存,直接播缓存 ${f.name}")
            playUri(Uri.fromFile(f), track, gen)
            probeAndUpdateFormat(track, f)
            evaluatePrefetch()
            return
        }
        // 3) 没 sourceId(榜单待匹配)或本地歌丢了文件:直接换源匹配
        if (track.sourceId.isBlank() || track.source == Source.LOCAL) {
            fallback(original, gen, tried)
            return
        }
        // 4) 云端:取流计划(直链/DASH/HLS/Deezer 解密)
        Shared.statusText.value = "正在获取播放地址…"
        val plan = resolvePlan(track)
        if (gen != Shared.generation) return
        if (plan == null) {
            AppLog.log("播放", "${track.source.label} 取流失败「${track.title}」,换源")
            fallback(original, gen, tried)
            return
        }
        updateCurrentFormat(track, plan.formatInfo ?: track.formatInfo)
        Shared.statusText.value = ""
        val mode = Shared.streamMode.value
        val canStreamDirect = plan.kind == PlanKind.DIRECT && !plan.deezerDecrypt &&
            !plan.url.isNullOrBlank()

        // 纯流 + 直链:直接流播,不落盘不进缓存索引
        if (mode == StreamMode.STREAM_ONLY && canStreamDirect) {
            AppLog.log("播放", "${track.source.label} 纯流直链流播「${track.title}」")
            Shared.streamFallbackActive = true
            playUri(Uri.parse(plan.url), track, gen)
            startWatchdog(original, gen, tried)
            evaluatePrefetch()
            return
        }

        // 边听边缓存/下载(纯流的 Deezer/DASH/HLS 下到临时目录):
        // 下载写 .part,到约 5% 用增长文件起播;接管预缓存的同一份下载不重下
        val active = adoptPrefetch(track)
            ?: Shared.currentDownload?.takeIf {
                it.track.id == track.id && !it.feed.isFailed
            }
            ?: startDownload(track, plan, mode, isPrefetch = false)
        Shared.currentDownload = active
        attachCurrentWatcher(active, original, gen, tried)
        Shared.statusText.value = "缓存中…"
        AppLog.log("播放", "${track.source.label} 缓存优先:等缓存到约5%边播" +
            "(阈值 ${active.feed.readyThreshold}B),直链只作兜底")

        // 等 5% 阈值,最多等 3 秒;期间下完/失败立刻返回
        val ready = waitFeedReady(active, timeoutMs = 3_000)
        if (gen != Shared.generation) return
        when {
            active.feed.isFailed -> {
                if (canStreamDirect) {
                    AppLog.log("播放", "缓存失败,改直链流播兜底")
                    Shared.streamFallbackActive = true
                    playUri(Uri.parse(plan.url), track, gen)
                    startWatchdog(original, gen, tried)
                } else {
                    fallback(original, gen, tried)
                    return
                }
            }
            ready -> {
                // 已下完且文件就绪:直接播本地,不走增长文件
                val donePath = active.finalPath?.takeIf { File(it).exists() }
                if (donePath != null && active.deferred.isCompleted) {
                    val t = track.copy(localPath = donePath)
                    replaceQueueEntry(t)
                    Shared.current.value = t
                    Shared.cacheProgress.value = 1f
                    Shared.statusText.value = ""
                    playUri(Uri.fromFile(File(donePath)), t, gen)
                    probeAndUpdateFormat(t, File(donePath))
                } else {
                    AppLog.log("播放", "${track.source.label} 缓存到约5%,边缓存边播")
                    playFeed(active, track, gen)
                    startWatchdog(original, gen, tried)
                }
            }
            canStreamDirect -> {
                // 3 秒没到 5%:直链流先播,缓存继续下;缓存到 5% 时流还没出声就抢占边播,
                // 已出声不打断,下完再切本地续播
                AppLog.log("播放", "缓存 3 秒还没到5%,启动直链流兜底(缓存继续下)")
                Shared.streamFallbackActive = true
                Shared.waitingActive = active
                playUri(Uri.parse(plan.url), track, gen)
                startWatchdog(original, gen, tried)
                Shared.scope.launch {
                    if (waitFeedReady(active, timeoutMs = 60_000) &&
                        gen == Shared.generation && !Shared.isPlaying.value &&
                        Shared.playbackStartedGen == gen && !Shared.playingViaFeed
                    ) {
                        AppLog.log("播放", "缓存到5%,流播未出声,抢占边播")
                        Shared.waitingActive = null
                        playFeed(active, track, gen)
                    }
                }
            }
            else -> {
                // Deezer/DASH/HLS 无直链:等拼/解密到 5% 起播,失败换源
                AppLog.log("播放", "${track.source.label} 无直链,等缓存到5%边播")
                Shared.waitingActive = active
                startWatchdog(original, gen, tried)
                Shared.scope.launch {
                    val ok = waitFeedReady(active, timeoutMs = 120_000)
                    if (gen != Shared.generation) return@launch
                    Shared.waitingActive = null
                    when {
                        ok && !active.feed.isFailed && !Shared.playingViaFeed -> {
                            AppLog.log("播放", "${track.source.label} 缓存到约5%,边缓存边播")
                            playFeed(active, track, gen)
                        }
                        active.feed.isFailed -> fallback(original, gen, tried)
                        else -> Unit
                    }
                }
            }
        }
        evaluatePrefetch()
    }

    /** 等 feed 过 5% 阈值/下完;超时或失败返回 false。 */
    private suspend fun waitFeedReady(active: ActiveDownload, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (active.feed.isReady) return true
            if (active.feed.isFailed || active.deferred.isCompleted) {
                return active.feed.isReady
            }
            delay(50)
        }
        return active.feed.isReady
    }

    private fun mediaItemFor(track: Track, uri: Uri, mimeType: String? = null): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setMediaId(track.id)
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.displayTitle)
                    .setArtist(track.displayArtist)
                    .setAlbumTitle(track.displayAlbum)
                    .apply { track.coverUrl?.let { setArtworkUri(Uri.parse(it)) } }
                    .build()
            )
            .build()

    private fun playUri(uri: Uri, track: Track, gen: Int) {
        val player = ensurePlayer()
        Shared.playingViaFeed = false
        Shared.playbackStartedGen = gen
        player.setMediaItem(mediaItemFor(track, uri))
        player.prepare()
        player.playWhenReady = true
    }

    /** 边缓存边播:ExoPlayer 自定义 DataSource 读增长中的 .part 文件。 */
    private fun playFeed(active: ActiveDownload, track: Track, gen: Int) {
        val player = ensurePlayer()
        Shared.playingViaFeed = true
        Shared.streamFallbackActive = false
        Shared.playbackStartedGen = gen
        // DASH/HLS 拼接与 Deezer 解密的容器已定(m4a/flac/mp3),给 mime 帮选 extractor;
        // 直链文件头自带格式,不给 mime 让 extractor 自己嗅探(防降档 mp3 误判 flac)
        val mime = when {
            active.plan.kind != PlanKind.DIRECT -> "audio/mp4"
            active.plan.deezerDecrypt -> mimeForExt(active.plan.ext)
            else -> null
        }
        val item = mediaItemFor(track, Uri.fromFile(active.feed.currentFile), mime)
        val source = ProgressiveMediaSource.Factory {
            GrowingFileDataSource(active.feed)
        }.createMediaSource(item)
        player.setMediaSource(source)
        player.prepare()
        player.playWhenReady = true
        if (Shared.statusText.value == "缓存中…") Shared.statusText.value = ""
    }

    private fun mimeForExt(ext: String): String? = when (ext.lowercase()) {
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "m4a", "mp4", "aac" -> "audio/mp4"
        "ogg", "oga", "opus" -> "audio/ogg"
        "wav" -> "audio/x-wav"
        else -> null
    }

    /** 15 秒不出声(且用户没暂停)判定播不了:先接已缓存 5% 的边播,否则换源。 */
    private fun startWatchdog(original: Track, gen: Int, tried: Set<Source>) {
        Shared.watchdogJob?.cancel()
        Shared.watchdogJob = Shared.scope.launch {
            delay(15_000)
            if (gen != Shared.generation) return@launch
            val player = PlayerHolder.player ?: return@launch
            if (!player.playWhenReady) return@launch          // 用户自己暂停了,不算失败
            if (Shared.isPlaying.value) return@launch          // 已经出声
            if (player.playbackState == Player.STATE_READY && player.currentPosition > 0) {
                return@launch
            }
            val active = Shared.currentDownload
            if (active != null && active.feed.isReady && !active.feed.isFailed &&
                !Shared.playingViaFeed &&
                Shared.current.value != null
            ) {
                AppLog.log("播放", "流播超时,接上已缓存5%的边播")
                Shared.waitingActive = null
                playFeed(active, Shared.current.value!!, gen)
                startWatchdog(original, gen, tried)
                return@launch
            }
            // 还在等无直链缓存拼到 5%(下载活着):再给一轮,不误判换源
            if (active != null && !active.deferred.isCompleted && !active.feed.isFailed &&
                Shared.waitingActive === active
            ) {
                startWatchdog(original, gen, tried)
                return@launch
            }
            AppLog.log("播放", "15 秒不出声,判定播不了,换源")
            fallback(original, gen, tried)
        }
    }

    // ------------------------------------------------------------------ 换源兜底

    private fun sourceUsable(src: Source): Boolean = when (src) {
        Source.SUBSONIC -> Subsonic.isConfigured
        Source.QOBUZ -> Qobuz.isLoggedIn
        Source.TIDAL -> runCatching { TidalService.isConfigured }.getOrDefault(false)
        Source.DEEZER -> runCatching { DeezerService.isConfigured }.getOrDefault(false)
        Source.LOCAL -> false
    }

    /** 按兜底链(音源优先级+Tidal+Deezer)依次搜同名同歌手,找到就播。 */
    private suspend fun fallback(original: Track, gen: Int, triedIn: Set<Source>) {
        if (Shared.fallbackActive) return  // 看门狗与 error 可能同时触发,只跑一轮换源
        Shared.fallbackActive = true
        try {
            var tried = triedIn
            // 没配置/没登录的家直接跳过,不误报「没有」
            val usableOrder = Source.fallbackOrder(Shared.sourcePriority.value)
                .filter { sourceUsable(it) }
            while (true) {
                if (gen != Shared.generation) return
                val nextSource = usableOrder.firstOrNull { it !in tried }
                if (nextSource == null) { allSourcesFailed(original, gen); return }
                val prevTried = tried.lastOrNull()
                Shared.statusText.value = when {
                    original.preferQobuz && prevTried == null ->
                        "正在${nextSource.label}找…"
                    original.preferQobuz ->
                        "${prevTried!!.label}没有,正在换${nextSource.label}…"
                    else -> "${original.source.label}播不了,正在换${nextSource.label}…"
                }
                AppLog.log("换源", "在${nextSource.label}找「${original.title}」- ${original.artist}")
                val found = findInSource(nextSource, original)
                tried = tried + nextSource
                if (gen != Shared.generation) return
                if (found != null) {
                    replaceQueueEntry(found)
                    Shared.statusText.value =
                        if (original.preferQobuz) "已在${nextSource.label}找到"
                        else "${original.source.label}播不了,已换${nextSource.label}"
                    AppLog.log("换源", "${nextSource.label}匹配上「${found.title}」- ${found.artist}")
                    Shared.fallbackActive = false
                    resolveAndPlay(original, found, gen, tried)
                    return
                }
                AppLog.log("换源", "${nextSource.label}没搜到「${original.title}」")
            }
        } finally {
            if (gen == Shared.generation) Shared.fallbackActive = false
        }
    }

    private suspend fun findFallback(original: Track, tried: MutableSet<Source>): Track? {
        for (src in Source.fallbackOrder(Shared.sourcePriority.value)) {
            if (src in tried || !sourceUsable(src)) continue
            tried += src
            findInSource(src, original)?.let { return it }
        }
        return null
    }

    private suspend fun findInSource(src: Source, original: Track): Track? {
        if (!sourceUsable(src)) return null
        val query = "${original.title} ${original.artist}".trim()
        // 私人服务器连不上给 6 秒短超时,不拖住换源
        val timeoutMs = if (src == Source.SUBSONIC) 6_000L else 15_000L
        val cands = withTimeoutOrNull(timeoutMs) {
            runCatching {
                when (src) {
                    Source.QOBUZ -> Qobuz.searchTracks(query)
                    Source.SUBSONIC -> Subsonic.search(query)
                    Source.TIDAL -> TidalService.search(query)
                    Source.DEEZER -> DeezerService.search(query)
                    Source.LOCAL -> emptyList()
                }
            }.getOrDefault(emptyList())
        } ?: emptyList()
        val usable = cands.filter { it.sourceId.isNotBlank() }
        return NameMatch.best(original.title, original.artist, usable.filter { !it.vip })
            ?: NameMatch.best(original.title, original.artist, usable)
    }

    private fun allSourcesFailed(original: Track, gen: Int) {
        Shared.fallbackActive = false
        if (gen != Shared.generation) return
        Shared.consecutiveFailures++
        Shared.cacheProgress.value = -1f
        val q = Shared.queue.value
        val hasNext = Shared.queueIndex.value < q.lastIndex ||
            Shared.playMode.value == PlayMode.SHUFFLE && q.size > 1
        AppLog.log("换源", "四家都没有能播的「${original.title}」(连续失败 ${Shared.consecutiveFailures})")
        if (Shared.consecutiveFailures >= 3 || !hasNext) {
            Shared.statusText.value = "私人服务器、Qobuz、Tidal、Deezer 都没有「${original.title}」"
            PlayerHolder.player?.playWhenReady = false
            Shared.isPlaying.value = false
        } else {
            Shared.statusText.value = "「${original.title}」播不了,跳到下一首"
            advance(manual = false)
        }
    }

    private fun advance(manual: Boolean) {
        val q = Shared.queue.value
        if (q.isEmpty()) return
        val cur = Shared.queueIndex.value
        when (Shared.playMode.value) {
            PlayMode.REPEAT_ONE -> if (!manual) {
                val p = ensurePlayer(); p.seekTo(0); p.playWhenReady = true; return
            } else if (cur < q.lastIndex) Shared.queueIndex.value = cur + 1
            else return
            PlayMode.SHUFFLE -> {
                if (q.size == 1) { ensurePlayer().seekTo(0); return }
                Shared.shuffleHistory.addLast(cur)
                // 用预决定的下一首(预缓存的就是它),没有才现抽
                val planned = plannedNextIndex()
                Shared.queueIndex.value = planned ?: run {
                    var nxt = cur
                    while (nxt == cur) nxt = q.indices.random()
                    nxt
                }
            }
            PlayMode.SEQUENTIAL -> {
                if (cur < q.lastIndex) Shared.queueIndex.value = cur + 1
                else {
                    if (!manual) {
                        Shared.statusText.value = ""
                        Shared.isPlaying.value = false
                    }
                    return
                }
            }
        }
        loadCurrent()
    }

    private fun replaceQueueEntry(track: Track) {
        val q = Shared.queue.value.toMutableList()
        val idx = Shared.queueIndex.value
        if (idx in q.indices) { q[idx] = track; Shared.queue.value = q }
    }

    // ------------------------------------------------------------------ 衔接预缓存

    /**
     * 预决定下一首下标:顺序=下一首,随机=提前抽好并记住(切歌就用它,
     * 预缓存的正是它),单曲循环/队尾=无。队列变了靠 trackId 校验作废重抽。
     */
    private fun plannedNextIndex(): Int? {
        val q = Shared.queue.value
        val cur = Shared.queueIndex.value
        if (q.size <= 1 || cur !in q.indices) return null
        return when (Shared.playMode.value) {
            PlayMode.REPEAT_ONE -> null
            PlayMode.SEQUENTIAL -> (cur + 1).takeIf { it < q.size }
            PlayMode.SHUFFLE -> {
                val planned = Shared.plannedNextIndex
                if (planned in q.indices && planned != cur &&
                    q[planned].id == Shared.plannedNextTrackId
                ) {
                    planned
                } else {
                    var nxt = cur
                    while (nxt == cur) nxt = q.indices.random()
                    Shared.plannedNextIndex = nxt
                    Shared.plannedNextTrackId = q[nxt].id
                    nxt
                }
            }
        }
    }

    /**
     * 现在能不能启动下一首预缓存:当前歌已起播且自己的边听缓存下完/不忙,
     * 或已临近结尾(剩 ≤45 秒)才放行,不抢当前;位置循环每 2 秒重新评估。
     */
    private fun canPrefetchNow(): Boolean {
        val player = PlayerHolder.player ?: return false
        if (!player.playWhenReady) return false
        val duration = Shared.durationMs.value
        val remaining = if (duration > 0) duration - Shared.positionMs.value else 0L
        val currentBusy = Shared.currentDownload?.deferred?.isActive == true
        if (currentBusy) {
            return Shared.isPlaying.value && remaining in 1..45_000
        }
        if (!Shared.isPlaying.value) return false // 还在匹配/取流/等 5%:先让当前出声
        // 纯流当前靠网络流播:临近结尾(≤60 秒)再预缓存,免得整首两条流抢带宽
        if (Shared.streamMode.value == StreamMode.STREAM_ONLY &&
            Shared.streamFallbackActive && remaining > 60_000
        ) return false
        return true
    }

    private fun evaluatePrefetch() {
        val nextIdx = plannedNextIndex() ?: return
        val next = Shared.queue.value.getOrNull(nextIdx) ?: return
        if (Shared.prefetchForTrackId == next.id) return // 已在预缓存/已预缓存好
        if (Shared.prefetchForTrackId != null) cancelPrefetch() // 预备的是别的歌,作废
        // 本地已有(本地歌/已下载/已缓存):切歌直接播,不用预缓存
        if (next.localPath != null && File(next.localPath).exists()) {
            Shared.prefetchForTrackId = next.id
            return
        }
        if (Library.downloadedPath(appContext, next) != null ||
            cacheFileExisting(next) != null
        ) {
            Shared.prefetchForTrackId = next.id
            AppLog.log("衔接", "下一首已在本地「${next.title}」,切歌直接播")
            return
        }
        if (Shared.currentDownload?.track?.id == next.id) {
            // 当前正在边听下载的就是下一首(队列重复曲目),下完缓存自然命中
            Shared.prefetchForTrackId = next.id
            return
        }
        if (!canPrefetchNow()) {
            if (Shared.prefetchDeferredLogId != next.id) {
                Shared.prefetchDeferredLogId = next.id
                AppLog.log("衔接", "下一首预缓存延后「${next.title}」:等当前起播且缓存不忙,不抢当前")
            }
            return
        }
        Shared.prefetchForTrackId = next.id
        Shared.prefetchDeferredLogId = null
        AppLog.log("衔接", "开始预缓存下一首「${next.title}」音源=${next.source.label} " +
            "模式=${Shared.streamMode.value}")
        Shared.prefetchJob?.cancel()
        Shared.prefetchJob = Shared.scope.launch {
            // 榜单歌/无 id:先按兜底链匹配出实播版本再预缓存,队列条目同步换掉
            var candidate: Track? = next
            if (next.preferQobuz || next.sourceId.isBlank() ||
                next.source == Source.LOCAL
            ) {
                candidate = findFallback(next, mutableSetOf())
                if (candidate == null) {
                    AppLog.log("衔接", "下一首榜单歌没匹配到「${next.title}」,切歌时再找")
                    return@launch
                }
                val q = Shared.queue.value.toMutableList()
                if (nextIdx in q.indices && q[nextIdx].id == next.id) {
                    q[nextIdx] = candidate
                    Shared.queue.value = q
                    Shared.plannedNextTrackId = candidate.id
                }
                if (Library.downloadedPath(appContext, candidate) != null ||
                    cacheFileExisting(candidate) != null
                ) return@launch
            }
            val cand = candidate ?: return@launch
            // 榜单歌匹配出的实播版本 id 与榜单条目不同:预缓存标记跟实播版本走,
            // 切歌时 loadCurrent 才认得出是同一首、接管预缓存不取消
            Shared.prefetchForTrackId = cand.id
            val plan = resolvePlan(cand) ?: run {
                AppLog.log("衔接", "下一首取流失败「${cand.title}」,切歌时再试")
                return@launch
            }
            // 预缓存期间用户可能已切歌/改队列:目标变了/已成当前歌就不启动
            if (Shared.prefetchForTrackId != cand.id) return@launch
            if (Shared.current.value?.id == cand.id ||
                Shared.currentDownload?.track?.id == cand.id
            ) return@launch
            Shared.prefetchDownload = startDownload(
                cand, plan, Shared.streamMode.value, isPrefetch = true)
        }
    }

    /** 切到预缓存那首时接管它的下载(feed 已过 5% 就立刻边播,不重下)。 */
    private fun adoptPrefetch(track: Track): ActiveDownload? {
        val active = Shared.prefetchDownload ?: return null
        if (active.track.id != track.id) return null
        if (active.feed.isFailed ||
            (active.deferred.isCompleted && active.finalPath == null)
        ) {
            // 预缓存已失败:丢弃,当前歌重新取流下载,不拿失败的 feed 播
            Shared.prefetchDownload = null
            Shared.prefetchForTrackId = null
            return null
        }
        Shared.prefetchDownload = null
        Shared.prefetchForTrackId = null
        Shared.prefetchJob?.cancel()
        AppLog.log("衔接", "切歌用上预缓存「${track.title}」已写=${active.feed.writtenBytes}B")
        return active
    }

    private fun cancelPrefetch() {
        Shared.prefetchJob?.cancel()
        Shared.prefetchJob = null
        Shared.prefetchDownload?.let {
            it.feed.close()
            it.deferred.cancel()
        }
        Shared.prefetchDownload = null
        Shared.prefetchForTrackId = null
    }

    private fun cancelCurrentDownload() {
        Shared.currentDownload?.let {
            it.feed.close()
            it.deferred.cancel()
        }
        Shared.currentDownload = null
        Shared.waitingActive = null
    }

    // ------------------------------------------------------------------ 下载/缓存引擎

    /** 取流计划:统一四音源的直链/DASH/HLS/Deezer 解密形态。 */
    private enum class PlanKind { DIRECT, DASH, HLS }

    private data class ResolvedPlan(
        val kind: PlanKind,
        val url: String?,
        val manifest: String?,
        val ext: String,
        val formatInfo: AudioFormatInfo?,
        val deezerDecrypt: Boolean,
        val deezerTrackId: String?,
    )

    private data class Segment(
        val url: String,
        val offset: Long = -1,
        val length: Long = -1,
    )

    /** 一份进行中的边听下载(当前歌或预缓存下一首),feed 供边播读取。 */
    private class ActiveDownload(
        val track: Track,
        val plan: ResolvedPlan,
        val mode: StreamMode,
        val destDir: File,
        val predictedDest: File,
        val feed: ProgressiveFeed,
        val isPrefetch: Boolean,
    ) {
        lateinit var deferred: Deferred<String?>
        val finalized = AtomicBoolean(false)
        @Volatile var finalPath: String? = null
        @Volatile var lastProgressPct: Int = -1
        @Volatile var lastMilestone: Int = 0
    }

    /** OkHttp 调用登记表:协程取消时把在飞的请求一起掐掉,不留僵尸下载抢带宽。 */
    private class CallRegistry {
        private val calls = ConcurrentHashMap.newKeySet<Call>()
        fun <T> execute(call: Call, block: (okhttp3.Response) -> T): T {
            calls += call
            try {
                return call.execute().use(block)
            } finally {
                calls -= call
            }
        }
        fun cancelAll() = calls.forEach { runCatching { it.cancel() } }
    }

    // 分段并行要 8 路:Net.client 默认每 host 5 路不够,派生一个放宽 dispatcher 的
    // (共用连接池/超时配置,不改 Net.kt)
    private val downloadClient: OkHttpClient by lazy {
        Net.client.newBuilder()
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            .build()
    }

    private suspend fun resolvePlan(track: Track): ResolvedPlan? =
        withTimeoutOrNull(20_000) {
            runCatching {
                when (track.source) {
                    Source.QOBUZ -> {
                        if (!Qobuz.isLoggedIn) null else Qobuz.streamUrl(track)
                            ?.takeIf { it.isNotBlank() }?.let { url ->
                                ResolvedPlan(
                                    PlanKind.DIRECT, url, null,
                                    extFromUrlOrType(url, "") ?: "flac",
                                    track.formatInfo, false, null)
                            }
                    }
                    Source.SUBSONIC -> Subsonic.streamUrl(track)
                        ?.takeIf { it.isNotBlank() }?.let { url ->
                            ResolvedPlan(
                                PlanKind.DIRECT, url, null,
                                track.extra.lowercase().ifBlank { "flac" },
                                track.formatInfo, false, null)
                        }
                    Source.TIDAL -> TidalService.streamPlan(track)?.let { convertPlan(it, track) }
                    Source.DEEZER -> DeezerService.streamPlan(track)?.let { convertPlan(it, track) }
                    Source.LOCAL -> null
                }
            }.getOrNull()
        }

    /**
     * StreamPlan(ExtraSources 契约)-> 内部计划。kind 用枚举名对接,
     * manifest 兼容 String/ByteArray 两种落法,url/ext/trackId 统一转字符串。
     */
    private fun convertPlan(plan: StreamPlan, track: Track): ResolvedPlan? {
        val kind = when (plan.kind.name.uppercase()) {
            "DASH" -> PlanKind.DASH
            "HLS" -> PlanKind.HLS
            else -> PlanKind.DIRECT
        }
        val url = (plan.url as Any?)?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val manifest = when (val m = plan.manifest as Any?) {
            is String -> m.takeIf { it.isNotBlank() }
            is ByteArray -> String(m, Charsets.UTF_8).takeIf { it.isNotBlank() }
            else -> null
        }
        var ext = (plan.ext as Any?)?.toString()?.trim()?.trimStart('.')?.lowercase()
            .orEmpty()
        if (ext.isBlank()) {
            ext = when {
                kind != PlanKind.DIRECT -> "m4a"
                track.source == Source.DEEZER -> "flac"
                url != null -> extFromUrlOrType(url, "") ?: "flac"
                else -> "flac"
            }
        }
        if (kind == PlanKind.DIRECT && url == null) return null
        if (kind == PlanKind.DASH && manifest == null && url == null) return null
        if (kind == PlanKind.HLS && url == null) return null
        return ResolvedPlan(
            kind = kind,
            url = url,
            manifest = manifest,
            ext = ext,
            formatInfo = plan.formatInfo ?: track.formatInfo,
            deezerDecrypt = plan.deezerDecrypt,
            deezerTrackId = (plan.trackId as Any?)?.toString()
                ?.takeIf { it.isNotBlank() } ?: track.sourceId,
        )
    }

    /** 估算总大小:格式信息真实大小 > 码率×时长 > 按格式粗估(同 iOS)。 */
    private fun estimatedBytes(track: Track, plan: ResolvedPlan): Long {
        val info = plan.formatInfo ?: track.formatInfo
        val size = info?.sizeBytes ?: 0L
        if (size > 0) return size
        if (track.durationSec <= 0) return 0
        val bitrate = info?.bitrateKbps ?: 0
        if (bitrate > 0) return bitrate.toLong() * 1000 / 8 * track.durationSec
        val bytesPerSecond = when (plan.ext.lowercase()) {
            "flac" -> 112_500L
            "wav" -> 176_400L
            else -> 40_000L
        }
        return bytesPerSecond * track.durationSec
    }

    private fun destDirFor(mode: StreamMode): File = when (mode) {
        StreamMode.DOWNLOAD -> Library.musicDir(appContext)
        StreamMode.CACHE -> Library.cacheDir(appContext)
        // 纯流的 Deezer/DASH/HLS:临时目录,不进库不进缓存索引,系统自动清理
        StreamMode.STREAM_ONLY -> File(appContext.cacheDir, "stream-temp")
            .apply { mkdirs() }
    }

    private fun startDownload(
        track: Track, plan: ResolvedPlan, mode: StreamMode, isPrefetch: Boolean,
    ): ActiveDownload {
        val dir = destDirFor(mode)
        val dest = destFile(track, dir, plan.ext)
        val part = File(dir, dest.name + ".part")
        val feed = ProgressiveFeed(part, estimatedBytes(track, plan), plan.ext)
        val active = ActiveDownload(track, plan, mode, dir, dest, feed, isPrefetch)
        AppLog.log("下载", "开始 ${track.source.label}「${track.title}」kind=${plan.kind}" +
            (if (plan.deezerDecrypt) " 边下边解密" else "") +
            " 落点=${when (mode) {
                StreamMode.DOWNLOAD -> "音乐库"
                StreamMode.CACHE -> "缓存"
                StreamMode.STREAM_ONLY -> "临时"
            }}" + (if (isPrefetch) " 预缓存" else "") +
            " 阈值=${feed.readyThreshold}B")
        active.deferred = Shared.scope.async {
            try {
                downloadToFeed(active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("下载", "下载失败「${track.title}」:${e.message}")
                null
            }
        }
        // 收尾(进库索引/歌词)只做一次,当前歌与预缓存共用
        Shared.scope.launch {
            val path = runCatching { active.deferred.await() }.getOrNull()
            finalizeDownload(active, path)
        }
        return active
    }

    private fun finalizeDownload(active: ActiveDownload, path: String?) {
        if (path == null || !active.finalized.compareAndSet(false, true)) return
        active.finalPath = path
        if (active.mode == StreamMode.DOWNLOAD) {
            Library.markDownloaded(appContext, active.track, path)
            Shared.onLibraryChanged?.invoke()
        }
        Shared.scope.launch { fetchLyricsToFile(active.track, path) }
        AppLog.log("下载", "下完「${active.track.title}」${File(path).name} " +
            "(${File(path).length()}B)")
    }

    /**
     * 当前歌下载的完成处理:下完切本地文件续播位置;
     * 失败且没在出声就换源(流兜底已出声则继续流播,不打断)。
     */
    private fun attachCurrentWatcher(
        active: ActiveDownload, original: Track, gen: Int, tried: Set<Source>,
    ) {
        Shared.scope.launch {
            val path = runCatching { active.deferred.await() }.getOrNull()
            if (gen != Shared.generation) return@launch
            if (Shared.current.value?.id != active.track.id) return@launch
            if (path != null) {
                finalizeDownload(active, path)
                switchToLocal(active, path, gen)
            } else if (!Shared.isPlaying.value && !Shared.playingViaFeed &&
                !Shared.streamFallbackActive
            ) {
                AppLog.log("播放", "缓存下载失败且未出声,换源")
                fallback(original, gen, tried)
            } else {
                AppLog.log("播放", "缓存下载失败,但已在出声,继续播不打断")
            }
        }
    }

    private fun switchToLocal(active: ActiveDownload, path: String, gen: Int): Boolean {
        if (gen != Shared.generation) return false
        val player = PlayerHolder.player ?: return false
        val current = Shared.current.value ?: return false
        if (current.localPath == path) return true
        val pos = player.currentPosition.coerceAtLeast(0)
        val duration = Shared.durationMs.value
        // 还没开始播(resolveAndPlay 会直接播本地)或快播完了:不切换免得卡顿/重播
        if (Shared.playbackStartedGen != gen) return false
        if (Shared.isPlaying.value && duration > 0 && duration - pos < 2_000) {
            return false
        }
        val wasPlaying = player.playWhenReady
        val localTrack = current.copy(localPath = path)
        replaceQueueEntry(localTrack)
        Shared.current.value = localTrack
        Shared.cacheProgress.value = 1f
        Shared.statusText.value = ""
        Shared.watchdogJob?.cancel()
        Shared.waitingActive = null
        AppLog.log("播放", "下完切本地续播「${localTrack.title}」位置=${pos}ms")
        playUri(Uri.fromFile(File(path)), localTrack, gen)
        if (pos > 0) player.seekTo(pos)
        player.playWhenReady = wasPlaying
        probeAndUpdateFormat(localTrack, File(path))
        evaluatePrefetch()
        return true
    }

    /**
     * 下载主体:写 .part 并更新 feed(5% 起播),下完校验文件头、改名落 dest。
     * 成功返回最终路径;失败抛异常并清 .part、feed.fail() 唤醒边播读取。
     */
    private suspend fun downloadToFeed(active: ActiveDownload): String =
        withContext(Dispatchers.IO) {
            val registry = CallRegistry()
            val job = currentCoroutineContext()[Job]
            val cancelHandle = job?.invokeOnCompletion(onCancelling = true) { cause -> if (cause is CancellationException) registry.cancelAll() }
            val part = active.feed.partFile
            try {
                active.destDir.mkdirs()
                // 已有同名成品(同歌手-歌名/同缓存 id)直接复用,不重复下
                existingDestFile(active)?.let { existing ->
                    active.feed.finish(existing, existing.length())
                    active.finalPath = existing.absolutePath
                    return@withContext existing.absolutePath
                }
                part.delete()
                part.parentFile?.mkdirs()
                part.createNewFile()
                when {
                    active.plan.kind == PlanKind.DASH -> {
                        val mpd = active.plan.manifest
                            ?: active.plan.url?.let { fetchText(it, registry) }
                            ?: throw IOException("DASH 清单缺失")
                        val segments = parseDash(
                            mpd, active.plan.url?.takeIf { it.startsWith("http") })
                        if (segments.isEmpty()) throw IOException("DASH 清单没有分段")
                        AppLog.log("下载", "DASH 共 ${segments.size} 段(含 init),并行拼接")
                        downloadOrdered(active, segments.size, firstAlone = true) { i ->
                            fetchSegment(segments[i], registry, "DASH", i, segments.size)
                        }
                    }
                    active.plan.kind == PlanKind.HLS -> {
                        val playlist = active.plan.url
                            ?: throw IOException("HLS 地址缺失")
                        val segments = resolveHlsSegments(playlist, 0, registry)
                        if (segments.isEmpty()) throw IOException("HLS 播放列表没有分段")
                        AppLog.log("下载", "HLS 共 ${segments.size} 段(含 init),并行拼接")
                        downloadOrdered(active, segments.size, firstAlone = true) { i ->
                            fetchSegment(segments[i], registry, "HLS", i, segments.size)
                        }
                    }
                    active.plan.deezerDecrypt -> {
                        val url = active.plan.url ?: throw IOException("Deezer 地址缺失")
                        // 先试 Range 分段并行(单连接慢);不支持 Range 回退单连接边下边解密
                        if (!downloadDeezerParallel(active, url, registry)) {
                            downloadSingle(active, url, registry)
                        }
                    }
                    else -> {
                        val url = active.plan.url ?: throw IOException("播放地址缺失")
                        downloadSingle(active, url, registry)
                    }
                }
                // 校验真是音频:防错误页/没解开的加密文件存成歌
                val written = part.length()
                val head = readHead(part, 16)
                val sniffed = sniffExt(head, head.size)
                if (written < 10_240 || sniffed == null) {
                    throw IOException(
                        if (active.plan.deezerDecrypt) "Deezer 解密后不是音频(ARL/账号权限问题?)"
                        else "下载到的不是音频(${written}B)")
                }
                val finalExt = sniffed
                val base = active.predictedDest.nameWithoutExtension
                val finalFile = File(active.destDir, "$base.$finalExt")
                if (finalFile.exists()) finalFile.delete()
                if (!part.renameTo(finalFile)) {
                    part.copyTo(finalFile, overwrite = true)
                    part.delete()
                }
                active.feed.finish(finalFile, finalFile.length())
                active.finalPath = finalFile.absolutePath
                finalFile.absolutePath
            } catch (e: CancellationException) {
                active.feed.fail()
                part.delete()
                throw e
            } catch (e: Exception) {
                active.feed.fail()
                part.delete()
                throw e
            } finally {
                cancelHandle?.dispose()
            }
        }

    private fun existingDestFile(active: ActiveDownload): File? {
        val base = active.predictedDest.nameWithoutExtension
        return active.destDir.listFiles()?.firstOrNull { f ->
            f.isFile && f.name.startsWith("$base.") && !f.name.endsWith(".part") &&
                f.length() > 10_240 && sniffExt(readHead(f, 16), 16) != null
        }
    }

    private fun readHead(file: File, count: Int): ByteArray = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(count)
            val n = raf.read(buf)
            if (n <= 0) ByteArray(0) else buf.copyOf(n)
        }
    }.getOrDefault(ByteArray(0))

    private fun onDownloadProgress(active: ActiveDownload, written: Long) {
        val estimated = active.feed.estimatedBytes
        if (estimated > 0) {
            val pct = (written * 100 / estimated).toInt().coerceIn(0, 99)
            for (mark in intArrayOf(25, 50, 75, 90)) {
                if (pct >= mark && mark > active.lastMilestone) {
                    active.lastMilestone = mark
                    AppLog.log("下载", "「${active.track.title}」进度 $mark% " +
                        "(${written}/${estimated}B)")
                }
            }
        }
        // 只有当前歌的下载驱动界面进度,预缓存不打扰
        if (Shared.currentDownload === active && estimated > 0) {
            val pct = (written * 100 / estimated).toInt()
            if (pct != active.lastProgressPct) {
                active.lastProgressPct = pct
                val fraction = (written.toFloat() / estimated).coerceIn(0f, 0.99f)
                Shared.scope.launch {
                    if (Shared.currentDownload === active) {
                        Shared.cacheProgress.value = fraction
                        if (!Shared.isPlaying.value) {
                            Shared.statusText.value =
                                if (active.mode == StreamMode.DOWNLOAD)
                                    "边听边下载 ${pctText(fraction)}"
                                else "边听边缓存 ${pctText(fraction)}"
                        }
                    }
                }
            }
        }
    }

    /**
     * 直链单连接边下边写 .part(Qobuz/私人/Tidal 直链,Deezer 回退也走这里边下边解密)。
     * 响应头拿到真实总长就修正 feed 估算(阈值跟着准)。
     */
    private suspend fun downloadSingle(
        active: ActiveDownload, url: String, registry: CallRegistry,
    ) {
        val part = active.feed.partFile
        val request = Request.Builder().url(url).header("User-Agent", UA).build()
        registry.execute(downloadClient.newCall(request)) { resp ->
            if (!resp.isSuccessful) throw IOException("下载 HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("下载无响应体")
            val contentType = body.contentType()?.toString()?.lowercase() ?: ""
            if (contentType.contains("text/html") ||
                contentType.contains("application/json")
            ) throw IOException("下载到的是错误页($contentType)")
            val total = body.contentLength()
            if (total > 0) active.feed.updateEstimated(total)
            val input = body.byteStream()
            val decryptor = if (active.plan.deezerDecrypt) {
                DeezerChunkDecryptor(
                    active.plan.deezerTrackId ?: active.track.sourceId)
            } else null
            var written = 0L
            var headBuffer = ByteArray(0)
            var headChecked = false
            FileOutputStream(part).use { out ->
                fun writePlain(plain: ByteArray) {
                    if (plain.isEmpty()) return
                    if (!headChecked) {
                        headBuffer = (headBuffer + plain).copyOf(
                            minOf(16, headBuffer.size + plain.size))
                        if (headBuffer.size >= 16) {
                            headChecked = true
                            if (sniffExt(headBuffer, headBuffer.size) == null &&
                                (active.plan.deezerDecrypt ||
                                    extFromUrlOrType(url, contentType) == null)
                            ) throw IOException(
                                if (active.plan.deezerDecrypt) "Deezer 解密后不是音频"
                                else "下载到的不是音频")
                        }
                    }
                    out.write(plain)
                    out.flush() // 边播在读这个文件,写多少立刻可见
                    written += plain.size
                    if (active.feed.update(written)) {
                        AppLog.log("下载", "已写 ${written}B 过起播阈值(约5%),通知边播")
                    }
                    onDownloadProgress(active, written)
                }
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val chunk = buf.copyOf(n)
                    writePlain(decryptor?.feed(chunk) ?: chunk)
                }
                decryptor?.let { writePlain(it.finish()) }
            }
            if (total > 0 && written < total) {
                throw IOException("下载不完整($written/$total)")
            }
        }
    }

    /** Deezer 流式解密:攒满 2048 字节一块再解,块序号从 0 递增。 */
    private class DeezerChunkDecryptor(private val trackId: String) {
        private var pending = ByteArray(0)
        private var chunkIndex = 0
        fun feed(data: ByteArray): ByteArray {
            val all = if (pending.isEmpty()) data else pending + data
            val fullChunks = all.size / 2048
            if (fullChunks == 0) {
                pending = all
                return ByteArray(0)
            }
            val out = ByteArrayOutputStream(fullChunks * 2048)
            for (i in 0 until fullChunks) {
                val chunk = all.copyOfRange(i * 2048, (i + 1) * 2048)
                out.write(DeezerDecrypt.decryptChunk(chunk, chunkIndex++.toLong(), trackId))
            }
            pending = all.copyOfRange(fullChunks * 2048, all.size)
            return out.toByteArray()
        }
        fun finish(): ByteArray {
            if (pending.isEmpty()) return ByteArray(0)
            val tail = DeezerDecrypt.decryptChunk(pending, chunkIndex++.toLong(), trackId)
            pending = ByteArray(0)
            return tail
        }
    }

    /**
     * Deezer Range 分段并行下载解密:HEAD 探总长/Accept-Ranges,约 32 段、
     * 起播前 3 路、过阈值 8 路,每段按起始块序号(偏移/2048)解密,按序写 .part。
     * 不支持 Range/探不到总长返回 false 回退单连接;并行中途失败且还没起播
     * 也回退单连接重下,已起播则抛错(回退会截断正在喂播放器的 .part)。
     */
    private suspend fun downloadDeezerParallel(
        active: ActiveDownload, url: String, registry: CallRegistry,
    ): Boolean {
        val total: Long = try {
            val head = Request.Builder().url(url).head()
                .header("User-Agent", UA).build()
            registry.execute(downloadClient.newCall(head)) { resp ->
                val acceptRanges = resp.header("Accept-Ranges")?.lowercase() ?: ""
                val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (!resp.isSuccessful || length <= 0 ||
                    !acceptRanges.contains("bytes")
                ) {
                    AppLog.log("Deezer", "HEAD 探 Range 不可用(HTTP ${resp.code} " +
                        "总长 $length Accept-Ranges=$acceptRanges),回退单连接")
                    -1L
                } else length
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.log("Deezer", "HEAD 探 Range 失败(${e.message}),回退单连接")
            -1L
        }
        if (total <= 0) return false

        // 段大小:约总长/32,夹在 256KB-2MB,向上取 2048 整数倍(解密块对齐)
        val rawSegment = (total / 32).coerceIn(262_144L, 2_097_152L)
        val segmentSize = (rawSegment + 2047) / 2048 * 2048
        val ranges = mutableListOf<Pair<Long, Long>>()
        var offset = 0L
        while (offset < total) {
            val length = minOf(segmentSize, total - offset)
            ranges += offset to length
            offset += length
        }
        active.feed.updateEstimated(total)
        AppLog.log("Deezer", "Range 并行下载 总长 ${total}B 共 ${ranges.size} 段×${segmentSize}B")
        val trackId = active.plan.deezerTrackId ?: active.track.sourceId
        return try {
            downloadOrdered(active, ranges.size, firstAlone = false) { i ->
                val (rangeOffset, rangeLength) = ranges[i]
                val cipher = fetchSegment(
                    Segment(url, rangeOffset, rangeLength), registry,
                    "Deezer", i, ranges.size)
                if (cipher.size.toLong() != rangeLength) {
                    throw IOException("Deezer 分段长度不对(${cipher.size}/$rangeLength)")
                }
                // 按 2048 块逐块解密,块序号 = 全局偏移/2048
                val out = ByteArrayOutputStream(cipher.size)
                var pos = 0
                while (pos < cipher.size) {
                    val end = minOf(pos + 2048, cipher.size)
                    val chunkIndex = (rangeOffset + pos) / 2048
                    out.write(DeezerDecrypt.decryptChunk(
                        cipher.copyOfRange(pos, end), chunkIndex, trackId))
                    pos = end
                }
                out.toByteArray()
            }
            AppLog.log("Deezer", "Range 并行下完(${active.feed.writtenBytes}B)")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (active.feed.isReady) throw e
            AppLog.log("Deezer", "Range 并行失败(${e.message}),还没起播,回退单连接")
            active.feed.reset()
            false
        }
    }

    /**
     * 分段并行下载+按序写 .part(DASH/HLS/Deezer 共用):起播前 3 路盯前段
     * (领先上限 4 段),过 5% 阈值放开 8 路(领先 16 段);下完先缓冲,
     * 按序号依次写文件并更新 feed。firstAlone 时 init 段先单独下先落盘。
     */
    private suspend fun downloadOrdered(
        active: ActiveDownload,
        count: Int,
        firstAlone: Boolean,
        fetch: suspend (Int) -> ByteArray,
    ) {
        val part = active.feed.partFile
        var written = 0L
        FileOutputStream(part).use { out ->
            fun writeOrdered(bytes: ByteArray) {
                out.write(bytes)
                out.flush()
                written += bytes.size
                if (active.feed.update(written)) {
                    AppLog.log("下载", "已写 ${written}B 过起播阈值(约5%),通知边播")
                }
                onDownloadProgress(active, written)
            }
            var startIndex = 0
            if (firstAlone && count > 0) {
                writeOrdered(fetch(0))
                startIndex = 1
            }
            if (startIndex >= count) return
            coroutineScope {
                val channel = Channel<Pair<Int, Result<ByteArray>>>(Channel.UNLIMITED)
                val buffer = HashMap<Int, ByteArray>()
                var nextWrite = startIndex
                var nextLaunch = startIndex
                var inFlight = 0
                var completed = startIndex
                fun concurrency() = if (active.feed.isReady) 8 else 3
                fun maxAhead() = if (active.feed.isReady) 16 else 4
                fun launchMore() {
                    while (nextLaunch < count &&
                        nextLaunch < nextWrite + maxAhead() &&
                        inFlight < concurrency()
                    ) {
                        val index = nextLaunch++
                        inFlight++
                        launch(Dispatchers.IO) {
                            val result = runCatching { fetch(index) }
                            channel.trySend(index to result)
                        }
                    }
                }
                launchMore()
                while (completed < count) {
                    val (index, result) = channel.receive()
                    inFlight--
                    completed++
                    buffer[index] = result.getOrElse { throw it }
                    while (true) {
                        val ready = buffer.remove(nextWrite) ?: break
                        writeOrdered(ready)
                        nextWrite++
                    }
                    launchMore()
                }
            }
        }
    }

    /** 单段下载(失败重试一次);Range 段服务器回整文件时按偏移切片。 */
    private suspend fun fetchSegment(
        segment: Segment, registry: CallRegistry,
        label: String, index: Int, total: Int,
    ): ByteArray {
        var lastError: Exception? = null
        for (attempt in 1..2) {
            currentCoroutineContext().ensureActive()
            try {
                val builder = Request.Builder().url(segment.url)
                    .header("User-Agent", UA)
                if (segment.offset >= 0 && segment.length > 0) {
                    builder.header("Range",
                        "bytes=${segment.offset}-${segment.offset + segment.length - 1}")
                }
                val bytes = registry.execute(
                    downloadClient.newCall(builder.build())) { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("$label 分段 HTTP ${resp.code}")
                    }
                    resp.body?.bytes() ?: throw IOException("$label 分段无响应体")
                }
                if (segment.offset >= 0 && segment.length > 0 &&
                    bytes.size.toLong() != segment.length
                ) {
                    // 服务器不认 Range 回了整文件:切出需要的段
                    val from = segment.offset
                    val to = segment.offset + segment.length
                    if (to <= bytes.size) {
                        return bytes.copyOfRange(from.toInt(), to.toInt())
                    }
                    throw IOException(
                        "$label 分段长度不对(${bytes.size}/${segment.length})")
                }
                if (index == 0 || (index + 1) % 20 == 0 || index + 1 == total) {
                    AppLog.log("下载", "$label 第 ${index + 1}/$total 段 ${bytes.size}B")
                }
                return bytes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                AppLog.log("下载", "$label 第 ${index + 1}/$total 段失败" +
                    "(尝试 $attempt):${e.message}")
            }
        }
        throw lastError ?: IOException("$label 分段下载失败")
    }

    private fun fetchText(url: String, registry: CallRegistry): String {
        val request = Request.Builder().url(url).header("User-Agent", UA).build()
        return registry.execute(downloadClient.newCall(request)) { resp ->
            if (!resp.isSuccessful) throw IOException("清单 HTTP ${resp.code}")
            resp.body?.string() ?: throw IOException("清单无响应体")
        }
    }

    // ------------------------------------------------------------------ HLS 拼接

    /**
     * HLS(Tidal EMU 等):解析 m3u8 拼 init+分段成 .m4a,不把播放列表当音频存。
     * master 选 BANDWIDTH 最高一路(无 variant 退 AUDIO rendition),
     * media 取 #EXT-X-MAP init + 各分段,支持 #EXT-X-BYTERANGE;
     * 加密 HLS(AES-128/SAMPLE-AES)拼不了,抛错走换源。
     */
    private suspend fun resolveHlsSegments(
        playlistUrl: String, depth: Int, registry: CallRegistry,
    ): List<Segment> {
        if (depth > 3) throw IOException("HLS 播放列表嵌套太深")
        val text = fetchText(playlistUrl, registry)
        if (!text.contains("#EXTM3U")) throw IOException("HLS 返回不是播放列表")
        val lines = text.lines().map { it.trim() }

        var variants = mutableListOf<Pair<Int, String>>()
        var audioRendition: String? = null
        var pendingBandwidth: Int? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF") ->
                    pendingBandwidth = hlsAttribute(line, "BANDWIDTH")?.toIntOrNull() ?: 0
                line.startsWith("#EXT-X-MEDIA") && line.contains("TYPE=AUDIO") &&
                    audioRendition == null ->
                    audioRendition = hlsAttribute(line, "URI")
                        ?.let { resolveUrl(it, playlistUrl) }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val bandwidth = pendingBandwidth
                    if (bandwidth != null) {
                        resolveUrl(line, playlistUrl)?.let { variants += bandwidth to it }
                    }
                    pendingBandwidth = null
                }
            }
        }
        variants.maxByOrNull { it.first }?.let { best ->
            AppLog.log("下载", "HLS master 共 ${variants.size} 路,选最高码率 ${best.first}")
            return resolveHlsSegments(best.second, depth + 1, registry)
        }
        audioRendition?.let {
            AppLog.log("下载", "HLS master 无 variant,用 AUDIO rendition")
            return resolveHlsSegments(it, depth + 1, registry)
        }

        val segments = mutableListOf<Segment>()
        var pendingRange: Pair<Long, Long>? = null
        var lastRangeEnd = 0L
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY") -> {
                    val method = hlsAttribute(line, "METHOD") ?: ""
                    if (!method.equals("NONE", ignoreCase = true)) {
                        throw IOException("HLS 加密($method),无法拼接下载")
                    }
                }
                line.startsWith("#EXT-X-MAP") -> {
                    val uri = hlsAttribute(line, "URI")
                        ?.let { resolveUrl(it, playlistUrl) }
                        ?: throw IOException("HLS init 段地址缺失")
                    val range = hlsAttribute(line, "BYTERANGE")
                        ?.let { parseByteRange(it, 0) }
                    segments += Segment(uri, range?.first ?: -1, range?.second ?: -1)
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    pendingRange = parseByteRange(
                        line.removePrefix("#EXT-X-BYTERANGE:"), lastRangeEnd)
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val uri = resolveUrl(line, playlistUrl) ?: continue
                    segments += Segment(
                        uri, pendingRange?.first ?: -1, pendingRange?.second ?: -1)
                    pendingRange?.let { lastRangeEnd = it.first + it.second }
                    pendingRange = null
                }
            }
        }
        AppLog.log("下载", "HLS media 解析出 ${segments.size} 段")
        return segments
    }

    private fun hlsAttribute(line: String, name: String): String? {
        val idx = line.indexOf("$name=")
        if (idx < 0) return null
        val rest = line.substring(idx + name.length + 1)
        return if (rest.startsWith("\"")) {
            rest.drop(1).substringBefore('"')
        } else {
            rest.substringBefore(',')
        }
    }

    /** BYTERANGE 形如 "length@offset" 或只有 length(接上一段)。返回 offset to length。 */
    private fun parseByteRange(spec: String, lastEnd: Long): Pair<Long, Long>? {
        val parts = spec.split("@")
        val length = parts.firstOrNull()?.toLongOrNull() ?: return null
        val offset = if (parts.size > 1) parts[1].toLongOrNull() ?: lastEnd else lastEnd
        return offset to length
    }

    private fun resolveUrl(ref: String, base: String?): String? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed
        }
        if (base == null) return null
        return runCatching {
            URI(base).resolve(trimmed.replace(" ", "%20")).toString()
        }.getOrNull()
    }

    // ------------------------------------------------------------------ DASH MPD 解析

    /**
     * 只解析点播音频需要的子集(同 iOS DASHManifestParser):选最高码率音频
     * Representation,展开 SegmentTemplate/SegmentTimeline、SegmentList、
     * SegmentBase,BaseURL 逐层(MPD→Period→AdaptationSet→Representation)
     * 相对解析。ContentProtection(真 DRM)抛错走换源。
     */
    private fun parseDash(mpd: String, baseHint: String?): List<Segment> {
        data class Template(
            var initialization: String? = null,
            var media: String? = null,
            var startNumber: Int = 1,
            var timescale: Double = 1.0,
            var duration: Double = 0.0,
            val timeline: MutableList<Triple<Long?, Long, Int>> = mutableListOf(),
        )
        data class Representation(
            var id: String = "",
            var bandwidth: Int = 0,
            var codecs: String = "",
            var mimeType: String = "",
            val baseURLs: MutableList<String> = mutableListOf(),
            var template: Template? = null,
            val segmentList: MutableList<Segment> = mutableListOf(),
            var segmentBaseInit: String? = null,
            var segmentBaseMedia: String? = null,
            var segmentBaseRange: Pair<Long, Long>? = null,
        )
        data class AdaptationSet(
            var mimeType: String = "",
            var contentType: String = "",
            var codecs: String = "",
            val baseURLs: MutableList<String> = mutableListOf(),
            var template: Template? = null,
            val representations: MutableList<Representation> = mutableListOf(),
        )

        var durationSec = 0.0
        var hasContentProtection = false
        val mpdBaseURLs = mutableListOf<String>()
        val periodBaseURLs = mutableListOf<String>()
        var periodTemplate: Template? = null
        val sets = mutableListOf<AdaptationSet>()

        val stack = mutableListOf<String>()
        var textBuffer = StringBuilder()
        var currentSet: AdaptationSet? = null
        var currentRep: Representation? = null
        var currentTemplate: Template? = null
        var templateOwner = "" // Representation / AdaptationSet / Period
        var inSegmentList = false

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(mpd.reader())
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name.substringAfterLast(':')
                    stack += name
                    textBuffer = StringBuilder()
                    fun attr(key: String): String? = parser.getAttributeValue(null, key)
                    when (name) {
                        "MPD" -> attr("mediaPresentationDuration")?.let {
                            durationSec = parseIsoDuration(it)
                        }
                        "Period" -> if (durationSec == 0.0) {
                            attr("duration")?.let { durationSec = parseIsoDuration(it) }
                        }
                        "AdaptationSet" -> currentSet = AdaptationSet(
                            mimeType = attr("mimeType") ?: "",
                            contentType = attr("contentType") ?: "",
                            codecs = attr("codecs") ?: "",
                        )
                        "Representation" -> currentRep = Representation(
                            id = attr("id") ?: "",
                            bandwidth = attr("bandwidth")?.toIntOrNull() ?: 0,
                            codecs = attr("codecs") ?: "",
                            mimeType = attr("mimeType") ?: "",
                        )
                        "SegmentTemplate" -> {
                            currentTemplate = Template(
                                initialization = attr("initialization"),
                                media = attr("media"),
                                startNumber = attr("startNumber")?.toIntOrNull() ?: 1,
                                timescale = attr("timescale")?.toDoubleOrNull() ?: 1.0,
                                duration = attr("duration")?.toDoubleOrNull() ?: 0.0,
                            )
                            templateOwner = when {
                                currentRep != null -> "Representation"
                                currentSet != null -> "AdaptationSet"
                                else -> "Period"
                            }
                        }
                        "S" -> currentTemplate?.timeline?.add(
                            Triple(
                                attr("t")?.toLongOrNull(),
                                attr("d")?.toLongOrNull() ?: 0L,
                                attr("r")?.toIntOrNull() ?: 0,
                            )
                        )
                        "SegmentList" -> inSegmentList = true
                        "Initialization" -> {
                            val source = attr("sourceURL")
                            if (inSegmentList) {
                                if (source != null) {
                                    currentRep?.segmentList?.add(Segment(source))
                                }
                            } else {
                                currentRep?.segmentBaseInit = source
                            }
                        }
                        "SegmentURL" -> {
                            val media = attr("media")
                            val range = attr("mediaRange")?.let { parseDashRange(it) }
                            if (inSegmentList) {
                                if (media != null) {
                                    currentRep?.segmentList?.add(
                                        Segment(media, range?.first ?: -1,
                                            range?.second ?: -1))
                                }
                            } else {
                                currentRep?.segmentBaseMedia = media
                                currentRep?.segmentBaseRange = range
                            }
                        }
                        "ContentProtection" -> hasContentProtection = true
                    }
                }
                XmlPullParser.TEXT -> textBuffer.append(parser.text ?: "")
                XmlPullParser.END_TAG -> {
                    val name = parser.name.substringAfterLast(':')
                    val text = textBuffer.toString().trim()
                    when (name) {
                        "BaseURL" -> {
                            val parent = stack.dropLast(1).lastOrNull() ?: ""
                            when (parent) {
                                "MPD" -> mpdBaseURLs += text
                                "Period" -> periodBaseURLs += text
                                "AdaptationSet" -> currentSet?.baseURLs?.add(text)
                                "Representation" -> currentRep?.baseURLs?.add(text)
                            }
                        }
                        "SegmentTemplate" -> {
                            when (templateOwner) {
                                "Representation" -> currentRep?.template = currentTemplate
                                "AdaptationSet" -> currentSet?.template = currentTemplate
                                else -> periodTemplate = currentTemplate
                            }
                            currentTemplate = null
                        }
                        "SegmentList" -> inSegmentList = false
                        "Representation" -> {
                            currentRep?.let { currentSet?.representations?.add(it) }
                            currentRep = null
                        }
                        "AdaptationSet" -> {
                            currentSet?.let { sets += it }
                            currentSet = null
                        }
                    }
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    textBuffer = StringBuilder()
                }
            }
            event = parser.next()
        }

        if (hasContentProtection) {
            throw IOException("DASH 加密(DRM),无法拼接下载")
        }
        val audioSets = sets.filter { set ->
            set.mimeType.startsWith("audio") || set.contentType == "audio" ||
                set.codecs.lowercase().contains("flac") ||
                set.codecs.lowercase().contains("mp4a") ||
                set.representations.any {
                    it.mimeType.startsWith("audio") ||
                        it.codecs.lowercase().contains("flac") ||
                        it.codecs.lowercase().contains("mp4a")
                }
        }
        val pool = (if (audioSets.isEmpty()) sets else audioSets)
            .flatMap { set -> set.representations.map { set to it } }
        val (set, rep) = pool.maxByOrNull { it.second.bandwidth }
            ?: throw IOException("DASH 清单没有音频轨")
        AppLog.log("下载", "DASH 选轨 id=${rep.id} bandwidth=${rep.bandwidth} " +
            "codecs=${rep.codecs.ifEmpty { set.codecs }} 时长=${durationSec}s")

        var base: String? = baseHint
        for (level in listOf(mpdBaseURLs, periodBaseURLs, set.baseURLs, rep.baseURLs)) {
            for (text in level) {
                resolveUrl(text, base)?.let { base = it }
            }
        }

        val segments = mutableListOf<Segment>()
        fun appendTemplate(template: String, number: Int, time: Long) {
            val expanded = expandDashTemplate(template, rep.id, rep.bandwidth, number, time)
            resolveUrl(expanded, base)?.let { segments += Segment(it) }
        }

        val template = rep.template ?: set.template ?: periodTemplate
        if (template?.media != null) {
            template.initialization?.let {
                appendTemplate(it, template.startNumber, 0)
            }
            if (template.timeline.isNotEmpty()) {
                var time = 0L
                var number = template.startNumber
                for ((t, d, r) in template.timeline) {
                    if (t != null) time = t
                    var repeats = r
                    if (repeats < 0) {
                        // r=-1:重复到 Period 结束
                        val total = durationSec * template.timescale
                        repeats = if (d > 0) {
                            maxOf(0, ((total - time) / d).toInt() - 1)
                        } else 0
                    }
                    for (i in 0..repeats) {
                        appendTemplate(template.media!!, number, time)
                        number++
                        time += d
                    }
                }
            } else if (template.duration > 0 && durationSec > 0) {
                val segmentSeconds = template.duration / template.timescale
                val count = kotlin.math.ceil(durationSec / segmentSeconds).toInt()
                for (i in 0 until count) {
                    appendTemplate(
                        template.media!!, template.startNumber + i,
                        (i * template.duration).toLong())
                }
            }
        } else if (rep.segmentList.isNotEmpty()) {
            for (segment in rep.segmentList) {
                resolveUrl(segment.url, base)?.let {
                    segments += Segment(it, segment.offset, segment.length)
                }
            }
        } else if (rep.segmentBaseMedia != null) {
            rep.segmentBaseInit?.let { init ->
                resolveUrl(init, base)?.let { segments += Segment(it) }
            }
            resolveUrl(rep.segmentBaseMedia!!, base)?.let {
                segments += Segment(
                    it, rep.segmentBaseRange?.first ?: -1,
                    rep.segmentBaseRange?.second ?: -1)
            }
        }
        AppLog.log("下载", "DASH 解析出 ${segments.size} 段")
        return segments
    }

    /** DASH mediaRange 形如 "start-end"(含端点),返回 offset to length。 */
    private fun parseDashRange(spec: String): Pair<Long, Long>? {
        val parts = spec.split("-")
        if (parts.size != 2) return null
        val start = parts[0].toLongOrNull() ?: return null
        val end = parts[1].toLongOrNull() ?: return null
        return start to (end - start + 1)
    }

    /** 模板展开:$RepresentationID$/$Bandwidth$/$Number$/$Number%04d$/$Time$,$$ 是转义。 */
    private fun expandDashTemplate(
        template: String, repId: String, bandwidth: Int, number: Int, time: Long,
    ): String {
        val result = StringBuilder()
        var rest = template
        while (true) {
            val dollar = rest.indexOf('$')
            if (dollar < 0) {
                result.append(rest)
                break
            }
            result.append(rest.substring(0, dollar))
            val after = rest.substring(dollar + 1)
            val end = after.indexOf('$')
            if (end < 0) {
                result.append('$').append(after)
                break
            }
            val token = after.substring(0, end)
            rest = after.substring(end + 1)
            when {
                token.isEmpty() -> result.append('$')
                token == "RepresentationID" -> result.append(repId)
                token == "Bandwidth" -> result.append(bandwidth)
                token.startsWith("Number") ->
                    result.append(formatDashNumber(number.toLong(), token))
                token.startsWith("Time") ->
                    result.append(formatDashNumber(time, token))
                else -> result.append('$').append(token).append('$')
            }
        }
        return result.toString()
    }

    private fun formatDashNumber(value: Long, token: String): String {
        val percent = token.indexOf('%')
        if (percent < 0) return value.toString()
        val width = token.substring(percent + 1).filter { it.isDigit() }
            .toIntOrNull() ?: 0
        return value.toString().padStart(width, '0')
    }

    /** ISO8601 时长 PT3M29.5S / PT1H2M3S -> 秒。 */
    private fun parseIsoDuration(text: String): Double {
        if (!text.startsWith("P")) return 0.0
        var total = 0.0
        var inTime = false
        var number = StringBuilder()
        for (ch in text.drop(1)) {
            when {
                ch == 'T' -> inTime = true
                ch.isDigit() || ch == '.' -> number.append(ch)
                else -> {
                    val value = number.toString().toDoubleOrNull() ?: 0.0
                    number = StringBuilder()
                    when (ch) {
                        'D' -> total += value * 86_400
                        'H' -> total += value * 3_600
                        'M' -> total += value * if (inTime) 60 else 2_592_000
                        'S' -> total += value
                    }
                }
            }
        }
        return total
    }

    // ------------------------------------------------------------------ 格式信息 / 歌词

    private fun updateCurrentFormat(track: Track, info: AudioFormatInfo?) {
        if (info == null) return
        Shared.currentFormat.value = info
        val current = Shared.current.value
        if (current != null && current.id == track.id &&
            current.formatInfo != info
        ) {
            val updated = current.copy(formatInfo = info)
            Shared.current.value = updated
            replaceQueueEntry(updated)
        }
    }

    /** 本地文件格式探测(FLAC STREAMINFO/MediaExtractor),回填 currentFormat。 */
    private fun probeAndUpdateFormat(track: Track, file: File) {
        Shared.scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    Library.probeFormatInfo(file, track.durationSec)
                }.getOrNull()
            }
            if (info != null && Shared.current.value?.id == track.id) {
                updateCurrentFormat(track, info)
            }
        }
    }

    /** 切歌自动补歌词触发点:LyricsAuto 多来源补全并缓存,失败静默。 */
    private fun triggerLyricsAuto(track: Track) {
        Shared.scope.launch {
            val text = try {
                LyricsAuto.fetch(track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (!text.isNullOrBlank()) {
                val audioPath = track.localPath
                    ?: Library.downloadedPath(appContext, track)
                    ?: Shared.currentDownload
                        ?.takeIf { it.track.id == track.id }?.finalPath
                if (audioPath != null) {
                    writeLyricsFile(audioPath, text)
                }
                AppLog.log("歌词", "自动补全歌词「${track.title}」(${text.length}字)")
            }
        }
    }

    private suspend fun fetchLyricsToFile(track: Track, audioPath: String) {
        runCatching {
            val lrcFile = File(audioPath.substringBeforeLast('.') + ".lrc")
            if (lrcFile.exists() && lrcFile.length() > 0) return
            var text = withTimeoutOrNull(15_000) {
                when (track.source) {
                    Source.QOBUZ -> Qobuz.lyrics(track)
                    Source.SUBSONIC -> Subsonic.lyrics(track)
                    Source.TIDAL, Source.DEEZER, Source.LOCAL -> null
                }
            }
            if (text.isNullOrBlank()) {
                // 原音源没有:Tidal/Deezer 及其他家走自动补全
                // (原音源→LRCLIB→网易云→QQ,见 LyricsAuto)
                text = try {
                    withTimeoutOrNull(20_000) { LyricsAuto.fetch(track) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            if (!text.isNullOrBlank()) writeLyricsFile(audioPath, text)
        }
    }

    private suspend fun writeLyricsFile(audioPath: String, text: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                val lrcFile = File(audioPath.substringBeforeLast('.') + ".lrc")
                if (!lrcFile.exists() || lrcFile.length() == 0L) {
                    lrcFile.writeText(text)
                }
            }
        }
    }

    // ------------------------------------------------------------------ 文件命名/缓存命中

    private fun destFile(track: Track, dir: File, ext: String): File {
        // 缓存/临时目录按 track.id 命名(便于命中查找);音乐库按「歌手 - 歌名」命名,
        // 同名文件直接复用,避免重复下载堆文件。
        val isLibrary = dir == Library.musicDir(appContext)
        val base = if (isLibrary) sanitize("${track.artist} - ${track.title}")
        else sanitize(track.id)
        return File(dir, "$base.$ext")
    }

    private fun cacheFileExisting(track: Track): File? {
        val dir = Library.cacheDir(appContext)
        val prefix = sanitize(track.id) + "."
        return dir.listFiles()?.firstOrNull {
            it.name.startsWith(prefix) && !it.name.endsWith(".part") && it.length() > 10_240
        }
    }

    // ------------------------------------------------------------------ Player 本体

    private fun ensurePlayer(): ExoPlayer {
        PlayerHolder.player?.let { p ->
            if (!Shared.listenerAttached) { p.addListener(listener); Shared.listenerAttached = true }
            return p
        }
        val player = ExoPlayer.Builder(appContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        PlayerHolder.player = player
        player.addListener(listener)
        Shared.listenerAttached = true
        attachEq(player.audioSessionId)
        return player
    }

    private fun ensureService() {
        runCatching {
            appContext.startService(Intent(appContext, PlaybackService::class.java))
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            Shared.isPlaying.value = isPlaying
            if (isPlaying) {
                Shared.consecutiveFailures = 0
                Shared.watchdogJob?.cancel()
                if (Shared.statusText.value == "缓冲中…" ||
                    Shared.statusText.value == "缓存中…"
                ) Shared.statusText.value = ""
                evaluatePrefetch()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            val player = PlayerHolder.player ?: return
            when (state) {
                Player.STATE_READY -> {
                    if (player.duration > 0) Shared.durationMs.value = player.duration
                    if (Shared.statusText.value == "缓冲中…" ||
                        Shared.statusText.value == "正在获取播放地址…"
                    ) Shared.statusText.value = ""
                    checkTrialStream(player)
                }
                Player.STATE_BUFFERING -> {
                    if (Shared.statusText.value.isEmpty()) {
                        Shared.statusText.value = "缓冲中…"
                    }
                }
                Player.STATE_ENDED -> {
                    Shared.isPlaying.value = false
                    onPlaybackEnded(player)
                }
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val original = Shared.attemptOriginal ?: Shared.current.value ?: return
            val gen = Shared.generation
            AppLog.log("播放", "播放器错误 ${error.errorCodeName}:${error.message}")
            // 边播文件已下完但读取撞上改名/估算长度:切本地文件从当前位置续播
            val active = Shared.currentDownload
            val finalPath = active?.finalPath
            val pos = PlayerHolder.player?.currentPosition ?: 0
            if (Shared.playingViaFeed && active != null && finalPath != null &&
                File(finalPath).exists() && Shared.feedRestarts < 3
            ) {
                Shared.feedRestarts++
                AppLog.log("播放", "边播出错但文件已下完,切本地续播 位置=${pos}ms")
                if (switchToLocal(active, finalPath, gen)) {
                    PlayerHolder.player?.seekTo(pos)
                    PlayerHolder.player?.playWhenReady = true
                    return
                }
            }
            Shared.scope.launch { fallback(original, gen, Shared.attemptTried) }
        }

        override fun onTracksChanged(tracks: Tracks) {
            // 解码器实际格式(采样率/声道)回填格式信息,云端估算以实际为准
            val current = Shared.current.value ?: return
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    if (!group.isTrackSelected(i)) continue
                    val format = group.getTrackFormat(i)
                    val old = Shared.currentFormat.value
                    val info = AudioFormatInfo(
                        format = old?.format?.takeIf { it.isNotBlank() }
                            ?: format.codecs?.uppercase()
                            ?: format.sampleMimeType?.substringAfter('/')?.uppercase()
                            ?: "",
                        sampleRateHz = if (format.sampleRate > 0) format.sampleRate
                            else old?.sampleRateHz ?: 0,
                        bitDepth = old?.bitDepth ?: 0,
                        bitrateKbps = if (format.bitrate > 0) format.bitrate / 1000
                            else old?.bitrateKbps ?: 0,
                        sizeBytes = old?.sizeBytes ?: 0L,
                        channels = if (format.channelCount > 0) format.channelCount
                            else old?.channels ?: 0,
                    )
                    updateCurrentFormat(current, info)
                    return
                }
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            attachEq(audioSessionId)
        }
    }

    /**
     * 试听片段检测:直链流实际时长远小于歌曲时长(<55%)判定试听,换源。
     * 只查直链流——边播增长文件的时长是估算的,本地文件时长可信,都不查。
     */
    private fun checkTrialStream(player: ExoPlayer) {
        if (!Shared.streamFallbackActive || Shared.playingViaFeed) return
        val current = Shared.current.value ?: return
        if (current.localPath != null) return
        val expectedMs = current.durationSec * 1000L
        val actualMs = player.duration
        if (expectedMs >= 90_000 && actualMs in 10_000 until expectedMs * 55 / 100) {
            val original = Shared.attemptOriginal ?: current
            AppLog.log("播放", "${current.source.label} 是试听片段" +
                "(${actualMs}ms/${expectedMs}ms),换源")
            Shared.streamFallbackActive = false
            Shared.scope.launch {
                fallback(original, Shared.generation, Shared.attemptTried)
            }
        }
    }

    private fun onPlaybackEnded(player: ExoPlayer) {
        val current = Shared.current.value
        val expectedMs = (current?.durationSec ?: 0) * 1000L
        val pos = Shared.positionMs.value
        val active = Shared.currentDownload
        // 边播时报的估算长度比真实短,提前 EOF:文件还没下完就从原位置重开边播等数据
        if (Shared.playingViaFeed && active != null && !active.feed.isFinished &&
            !active.feed.isFailed && expectedMs > 0 && pos < expectedMs * 9 / 10 &&
            Shared.feedRestarts < 3 && current != null
        ) {
            Shared.feedRestarts++
            AppLog.log("播放", "边播提前到估算尾部,原位置续播等缓存 位置=${pos}ms")
            playFeed(active, current, Shared.generation)
            player.seekTo(pos)
            return
        }
        // 试听片段播完(时长远小于歌曲时长):不跳下一首,换源找完整版
        val duration = Shared.durationMs.value
        if (current != null && current.localPath == null && !Shared.playingViaFeed &&
            expectedMs >= 90_000 && duration in 10_000 until expectedMs * 55 / 100
        ) {
            val original = Shared.attemptOriginal ?: current
            AppLog.log("播放", "试听片段播完,换源找完整版「${current.title}」")
            Shared.scope.launch {
                fallback(original, Shared.generation, Shared.attemptTried)
            }
            return
        }
        advance(manual = false)
    }

    private fun startPositionLoop() {
        if (Shared.positionJob?.isActive == true) return
        Shared.positionJob = Shared.scope.launch {
            var tick = 0
            while (isActive) {
                // player 已释放/状态异常时读位置会抛,吞掉这一轮,循环不能死
                runCatching {
                    val player = PlayerHolder.player
                    if (player != null && Shared.current.value != null) {
                        Shared.positionMs.value =
                            player.currentPosition.coerceAtLeast(0)
                        if (player.duration > 0) {
                            Shared.durationMs.value = player.duration
                        }
                        val active = Shared.currentDownload
                        when {
                            active != null && active.deferred.isActive -> {
                                val estimated = active.feed.estimatedBytes
                                if (estimated > 0) {
                                    Shared.cacheProgress.value =
                                        (active.feed.writtenBytes.toFloat() / estimated)
                                            .coerceIn(0f, 0.99f)
                                }
                            }
                            Shared.current.value?.localPath != null ->
                                Shared.cacheProgress.value = 1f
                            player.duration > 0 -> {
                                // 纯流播:缓存段 = 已缓冲比例
                                Shared.cacheProgress.value =
                                    (player.bufferedPosition.toFloat() / player.duration)
                                        .coerceIn(0f, 1f)
                            }
                        }
                    }
                }
                tick++
                if (tick % 8 == 0) { // 每 2 秒:预缓存门控重评估 + 边播起播兜底轮询
                    runCatching { evaluatePrefetch() }
                    val waiting = Shared.waitingActive
                    val current = Shared.current.value
                    if (waiting != null && current != null &&
                        waiting.feed.isReady && !waiting.feed.isFailed &&
                        !Shared.playingViaFeed &&
                        !Shared.isPlaying.value &&
                        PlayerHolder.player?.playWhenReady == true
                    ) {
                        AppLog.log("播放", "tick 兜底:缓存已过5%,起播")
                        Shared.waitingActive = null
                        playFeed(waiting, current, Shared.generation)
                    }
                }
                delay(250)
            }
        }
    }

    // ------------------------------------------------------------------ EQ 实现

    private fun attachEq(sessionId: Int) {
        if (sessionId == 0) return
        if (Shared.eqSessionId == sessionId && Shared.equalizer != null) return
        runCatching {
            Shared.equalizer?.release()
            val eq = Equalizer(0, sessionId)
            eq.enabled = true
            Shared.equalizer = eq
            Shared.eqSessionId = sessionId
            val deviceBands = eq.numberOfBands.toInt()
            for (i in 0 until EQ_BANDS) {
                var best = 0; var bestDiff = Int.MAX_VALUE
                for (b in 0 until deviceBands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000
                    val diff = kotlin.math.abs(centerHz - EQ_FREQS[i])
                    if (diff < bestDiff) { bestDiff = diff; best = b }
                }
                Shared.eqDeviceBand[i] = best.toShort()
                applyEqBand(i)
            }
        }
    }

    private fun applyEqBand(band: Int) {
        val eq = Shared.equalizer ?: return
        runCatching {
            val range = eq.bandLevelRange
            val level = Shared.eqLevels[band].coerceIn(range[0], range[1])
            eq.setBandLevel(Shared.eqDeviceBand[band], level)
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun pctText(f: Float) = "${(f * 100).toInt().coerceIn(0, 100)}%"

    private fun sanitize(name: String): String =
        name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifBlank { "unknown" }

    /** 文件头嗅探:认不出返回 null(多半是错误页/没解开的加密文件)。 */
    private fun sniffExt(head: ByteArray, lenIn: Int): String? {
        val len = minOf(lenIn, head.size)
        if (len < 4) return null
        fun s(from: Int, n: Int) =
            String(head, from, minOf(n, len - from), Charsets.US_ASCII)
        return when {
            s(0, 4) == "fLaC" -> "flac"
            s(0, 3) == "ID3" -> "mp3"
            s(0, 4) == "OggS" -> "ogg"
            s(0, 4) == "RIFF" -> "wav"
            s(0, 4) == "FORM" -> "aiff"
            s(0, 3) == "MAC" -> "ape"
            len >= 8 && (s(4, 4) == "ftyp" || s(4, 4) == "styp") -> "m4a"
            s(0, 4) == "DSD " || s(0, 3) == "FRM" -> "dsf"
            // WMA/ASF 头 GUID
            len >= 4 && head[0] == 0x30.toByte() && head[1] == 0x26.toByte() &&
                head[2] == 0xB2.toByte() && head[3] == 0x75.toByte() -> "wma"
            head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "mp3"
            else -> null
        }
    }

    private fun extFromUrlOrType(url: String, contentType: String): String? {
        val path = url.substringBefore('?').lowercase()
        for (ext in listOf("flac", "mp3", "m4a", "aac", "ogg", "wav", "ape", "dsf", "opus")) {
            if (path.endsWith(".$ext")) return ext
        }
        return when {
            contentType.contains("flac") -> "flac"
            contentType.contains("mpeg") || contentType.contains("mp3") -> "mp3"
            contentType.contains("mp4") || contentType.contains("m4a") -> "m4a"
            contentType.contains("ogg") -> "ogg"
            contentType.contains("wav") -> "wav"
            contentType.contains("aac") -> "aac"
            else -> null
        }
    }

    companion object {
        private const val PREFS = "player"
        private const val KEY_PLAY_MODE = "playMode"
        private const val KEY_STREAM_MODE = "streamMode"
        private const val KEY_SOURCE_PRIORITY = "sourcePriority"
        private const val KEY_EQ = "eq"
        private const val EQ_BANDS = 5
        private val EQ_FREQS = intArrayOf(60, 230, 910, 3600, 14000)
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0 Mobile Safari/537.36"
    }

    /** 跨引擎实例共享的状态(Activity 重建不丢队列)。 */
    private object Shared {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var appContext: Context? = null
        var initialized = false
        var listenerAttached = false
        var onLibraryChanged: (() -> Unit)? = null

        val current = MutableStateFlow<Track?>(null)
        val isPlaying = MutableStateFlow(false)
        val positionMs = MutableStateFlow(0L)
        val durationMs = MutableStateFlow(0L)
        val queue = MutableStateFlow<List<Track>>(emptyList())
        val queueIndex = MutableStateFlow(-1)
        val playMode = MutableStateFlow(PlayMode.SEQUENTIAL)
        val streamMode = MutableStateFlow(StreamMode.CACHE)
        val sourcePriority = MutableStateFlow(SourcePriority.SUBSONIC_FIRST)
        val statusText = MutableStateFlow("")
        val cacheProgress = MutableStateFlow(-1f)
        val currentFormat = MutableStateFlow<AudioFormatInfo?>(null)

        var generation = 0
        var playbackStartedGen = -1
        var consecutiveFailures = 0
        var attemptOriginal: Track? = null
        var attemptTried: Set<Source> = emptySet()
        var fallbackActive = false
        val shuffleHistory = ArrayDeque<Int>()

        var plannedNextIndex = -1
        var plannedNextTrackId: String? = null
        var prefetchForTrackId: String? = null
        var prefetchDeferredLogId: String? = null

        var playingViaFeed = false
        var streamFallbackActive = false
        var feedRestarts = 0
        var currentDownload: ActiveDownload? = null
        var prefetchDownload: ActiveDownload? = null
        var waitingActive: ActiveDownload? = null

        var loadJob: Job? = null
        var watchdogJob: Job? = null
        var prefetchJob: Job? = null
        var positionJob: Job? = null

        var equalizer: Equalizer? = null
        var eqSessionId = 0
        val eqLevels = ShortArray(EQ_BANDS)
        val eqDeviceBand = ShortArray(EQ_BANDS) { it.toShort() }
    }
}

/**
 * 边缓存边播的喂数通道:下载侧按序写 .part 并更新 writtenBytes,
 * 写到约 5% 播放引擎用 [GrowingFileDataSource] 从增长中的文件起播;
 * 下完改名落 dest 后 finish() 切到 dest,失败 fail() 唤醒等待的读取。
 * 线程安全:下载在 IO 线程、ExoPlayer 读取在 loader 线程。
 */
private class ProgressiveFeed(
    val partFile: File,
    estimatedBytes: Long,
    val ext: String,
) {
    @Volatile var estimatedBytes: Long = estimatedBytes
        private set
    @Volatile var currentFile: File = partFile
        private set
    @Volatile var writtenBytes: Long = 0
        private set
    @Volatile var isFinished: Boolean = false
        private set
    @Volatile var isFailed: Boolean = false
        private set
    @Volatile private var closed: Boolean = false
    private var readyFired = false
    private val lock = Object()

    /** 起播阈值:约 5% 估算大小,下限 192KB,上限 768KB,估算未知 512KB(同 iOS)。 */
    val readyThreshold: Long
        get() = if (estimatedBytes <= 0) 524_288L
        else (estimatedBytes / 20).coerceIn(196_608L, 786_432L)

    val isReady: Boolean get() = isFinished || writtenBytes >= readyThreshold

    /**
     * 报给 ExoPlayer 的 content length:下完报真实全长,有估算报估算,
     * 估算已被写盘超过就外推,绝不报 0、也不报已写字节本身(会被当文件到尾)。
     */
    fun reportedLength(): Long = when {
        isFinished -> maxOf(writtenBytes, 1L)
        estimatedBytes > writtenBytes -> estimatedBytes
        else -> maxOf(writtenBytes * 4, writtenBytes + 1_048_576L)
    }

    fun updateEstimated(total: Long) {
        if (total > 0) estimatedBytes = total
    }

    /** 下载侧写盘后调用;首次过阈值返回 true(打日志用)。 */
    fun update(written: Long): Boolean {
        var crossed = false
        synchronized(lock) {
            if (written > writtenBytes) writtenBytes = written
            if (!readyFired && writtenBytes >= readyThreshold) {
                readyFired = true
                crossed = true
            }
            lock.notifyAll()
        }
        return crossed
    }

    fun finish(destFile: File, totalBytes: Long) {
        synchronized(lock) {
            currentFile = destFile
            if (totalBytes > writtenBytes) writtenBytes = totalBytes
            isFinished = true
            lock.notifyAll()
        }
    }

    fun fail() {
        synchronized(lock) {
            isFailed = true
            lock.notifyAll()
        }
    }

    /** 被切歌/取消抢占:唤醒等待的读取让它报错退出(新歌已接管播放器)。 */
    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }

    /** Deezer 并行失败回退单连接重下:字节数归零(还没起播,没人在读)。 */
    fun reset() {
        synchronized(lock) {
            writtenBytes = 0
            readyFired = false
            isFailed = false
            currentFile = partFile
            lock.notifyAll()
        }
    }

    /**
     * 阻塞等 offset 处有数据(seek 到未缓存处也走这里等下载写到)。
     * 返回当前已写字节;失败/关闭抛 IOException,线程中断抛 InterruptedIOException。
     */
    fun awaitData(offset: Long): Long {
        synchronized(lock) {
            while (writtenBytes <= offset && !isFinished && !isFailed && !closed) {
                lock.wait(250)
                if (Thread.interrupted()) throw InterruptedIOException("读取被取消")
            }
            if ((isFailed || closed) && writtenBytes <= offset && !isFinished) {
                throw IOException(if (closed) "边播已被切歌取消" else "边听缓存下载失败")
            }
            return writtenBytes
        }
    }
}

/**
 * ExoPlayer 自定义 DataSource:读增长中的 .part 文件。
 * content length 报估算/真实全长;读到还没写到的位置阻塞等待下载,
 * seek 到未缓存位置同样等待;下完文件改名后自动切到 dest 继续读。
 */
private class GrowingFileDataSource(
    private val feed: ProgressiveFeed,
) : BaseDataSource(/* isNetwork = */ false) {

    private var uri: Uri? = null
    private var position: Long = 0
    private var bytesRemaining: Long = 0
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        position = dataSpec.position
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            // seek 到估算长度之外时,报的 length 至少盖住读取位置,免得立刻 EOF
            val reported = maxOf(feed.reportedLength(), position + 1_048_576L)
            (reported - position).coerceAtLeast(0)
        }
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        opened = true
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        var retries = 0
        while (true) {
            val written = feed.awaitData(position)
            if (position >= written) {
                // 已下完且读到真实尾部
                return C.RESULT_END_OF_INPUT
            }
            val toRead = minOf(
                length.toLong(), bytesRemaining, written - position,
            ).toInt()
            try {
                RandomAccessFile(feed.currentFile, "r").use { raf ->
                    raf.seek(position)
                    val n = raf.read(buffer, offset, toRead)
                    if (n > 0) {
                        position += n
                        bytesRemaining -= n
                        bytesTransferred(n)
                        return n
                    }
                }
                // 文件刚改名/长度还没刷出来:稍等重试,不当 EOF
                if (++retries > 40) throw IOException("边播文件读取失败")
                Thread.sleep(50)
            } catch (e: FileNotFoundException) {
                // .part 改名落 dest 的瞬间路径短暂不存在,等 feed 切到 dest
                if (++retries > 40) throw IOException("边播文件不存在", e)
                Thread.sleep(50)
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
        uri = null
    }
}

/**
 * 后台播放服务:只做 MediaSession 宿主。
 * player 来自 PlayerHolder(引擎建的那个);若服务先被系统拉起则自建并放回 holder。
 * Media3 会据此自动发媒体通知、处理锁屏/蓝牙按键,播放时提升为前台服务。
 * Manifest 需声明(由工程层负责):
 *   <service android:name=".PlaybackService" android:exported="false"
 *       android:foregroundServiceType="mediaPlayback">
 *       <intent-filter><action android:name="androidx.media3.session.MediaSessionService"/></intent-filter>
 *   </service>
 * 以及 FOREGROUND_SERVICE / FOREGROUND_SERVICE_MEDIA_PLAYBACK / POST_NOTIFICATIONS 权限。
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private var createdPlayerHere = false

    override fun onCreate() {
        super.onCreate()
        val player = PlayerHolder.player ?: ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also {
                PlayerHolder.player = it
                createdPlayerHere = true
            }
        session = MediaSession.Builder(this, player)
            .setId("lossless-player")
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = PlayerHolder.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        session?.run {
            // player 归引擎所有时只释放 session;服务自建且引擎不在了才释放 player
            if (createdPlayerHere && !PlayerHolder.engineAlive) {
                player.release()
                PlayerHolder.player = null
            }
            release()
        }
        session = null
        super.onDestroy()
    }
}
