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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

/**
 * 播放引擎 + 后台服务。
 *
 * 架构取舍（ExoPlayer 与 MediaSessionService 的关系）：
 * - PlayerEngine 持有唯一的 ExoPlayer（放在 [PlayerHolder] 里共享），所有播放逻辑
 *   （换源、边听边下、看门狗、EQ）直接操作这个 player，audioSessionId 也能直接拿到。
 * - PlaybackService 只做 MediaSession 宿主：onCreate 时取 PlayerHolder 里的同一个
 *   player 包一层 MediaSession，Media3 据此自动发媒体通知、处理锁屏/耳机按键、
 *   并在播放时把服务提升为前台服务。引擎首次播放时 startService 拉起它。
 * - 若服务被系统单独拉起（媒体按键唤醒）而 holder 里没有 player，服务自己建一个
 *   放回 holder，之后新建的 PlayerEngine 会直接采用它，不会双开。
 * - 队列/模式等状态放在 companion 里共享，Activity 重建后新引擎看到同一份状态，
 *   正在播的歌不会断。
 *
 * 注意：构造 PlayerEngine 必须在主线程（ExoPlayer 要求），MainActivity.onCreate 里建即可。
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

    /** 下载进库 / 删歌等导致本地库变化时回调，UI 借此刷新列表。 */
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
            Shared.streamMode.value = runCatching {
                StreamMode.valueOf(prefs.getString(KEY_STREAM_MODE, StreamMode.DOWNLOAD.name)!!)
            }.getOrElse {
                runCatching { prefs.edit().remove(KEY_STREAM_MODE).apply() }
                StreamMode.DOWNLOAD
            }
            Shared.sourcePriority.value = runCatching {
                SourcePriority.valueOf(
                    prefs.getString(KEY_SOURCE_PRIORITY, SourcePriority.SUBSONIC_FIRST.name)!!)
            }.getOrElse {
                runCatching { prefs.edit().remove(KEY_SOURCE_PRIORITY).apply() }
                SourcePriority.SUBSONIC_FIRST
            }
            for (i in 0 until EQ_BANDS) {
                // 旧数据类型不符(ClassCast)或损坏:该频段归零,不闪退
                Shared.eqLevels[i] =
                    runCatching { prefs.getInt(KEY_EQ + i, 0) }.getOrDefault(0).toShort()
            }
        }
        PlayerHolder.engineAlive = true
        // 不在启动时建 ExoPlayer/EQ:推迟到首次播放(toggle/play/next 都会 ensurePlayer),
        // 播放器初始化在个别机型抛异常也不连累打开 App。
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
        Shared.prefetchJob?.cancel()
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
    }

    fun setPlayMode(m: PlayMode) {
        Shared.playMode.value = m
        prefs.edit().putString(KEY_PLAY_MODE, m.name).apply()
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
    }

    fun removeFromQueue(index: Int) {
        val q = Shared.queue.value.toMutableList()
        if (index !in q.indices) return
        val wasPlaying = PlayerHolder.player?.playWhenReady == true
        q.removeAt(index)
        Shared.queue.value = q
        val cur = Shared.queueIndex.value
        when {
            q.isEmpty() -> {
                Shared.queueIndex.value = -1
                Shared.current.value = null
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
    }

    /** 手动下载进音乐库（始终进库，不受边听模式影响）。已下载直接返回 true。 */
    suspend fun downloadOnly(track: Track): Boolean {
        if (track.localPath != null && File(track.localPath).exists()) return true
        Library.downloadedPath(appContext, track)?.let { return true }
        // 先试原音源，拿不到地址就按音源优先级找同名同歌手的可下载版本
        val tried = mutableSetOf<Source>()
        // 榜单歌下载也按优先级匹配:不直下榜单出处版本,走兜底链匹配
        var candidate: Track? =
            if (track.sourceId.isNotBlank() && !track.preferQobuz) track else null
        while (true) {
            if (candidate == null) {
                candidate = findFallback(track, tried) ?: return false
            }
            tried += candidate.source
            val url = streamUrlFor(candidate)
            if (!url.isNullOrBlank()) {
                val path = downloadFile(candidate, url, Library.musicDir(appContext), null, null)
                if (path != null) {
                    Library.markDownloaded(appContext, candidate, path)
                    if (candidate.id != track.id) Library.markDownloaded(appContext, track, path)
                    fetchLyricsToFile(candidate, path)
                    Shared.onLibraryChanged?.invoke()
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
        Shared.loadJob?.cancel(); Shared.downloadJob?.cancel()
        Shared.watchdogJob?.cancel(); Shared.prefetchJob?.cancel()
        Shared.positionJob?.cancel()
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
        Shared.positionMs.value = 0
        Shared.durationMs.value = track.durationSec * 1000L
        Shared.cacheProgress.value = -1f
        Shared.statusText.value = ""
        Shared.downloadJob?.cancel()
        Shared.watchdogJob?.cancel()
        Shared.fallbackActive = false
        val gen = ++Shared.generation
        ensureService()
        Shared.loadJob?.cancel()
        Shared.loadJob = Shared.scope.launch {
            if (track.preferQobuz) {
                // 发现榜单歌(QQ 榜单只作列表):转成待匹配曲目(sourceId 留空),
                // resolveAndPlay 见空 id 直接走 fallback(),按音源优先级
                // 先去私人服务器或 Qobuz 匹配,匹配不到/播不了换另一家(同 iOS)。
                // 队列里仍保留榜单原条目,匹配成功后 replaceQueueEntry 换成实播版本。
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
     * 解析并播放一首。original 是队列里的原曲（换源时用它的歌名/歌手匹配），
     * track 是当前尝试的版本（可能是换源后的），tried 是已试过的音源。
     */
    private suspend fun resolveAndPlay(
        original: Track, track: Track, gen: Int, tried: Set<Source>,
    ) {
        if (gen != Shared.generation) return
        Shared.fallbackActive = false
        Shared.attemptOriginal = original
        Shared.attemptTried = tried
        Shared.current.value = track

        // 1) 本地文件 / 已下载
        val local = track.localPath?.takeIf { File(it).exists() }
            ?: Library.downloadedPath(appContext, track)
        if (local != null) {
            val t = if (track.localPath == local) track else track.copy(localPath = local)
            replaceQueueEntry(t)
            Shared.current.value = t
            Shared.cacheProgress.value = 1f
            playUri(Uri.fromFile(File(local)), t)
            maybePrefetchNext(gen)
            return
        }
        // 2) 边听边缓存留下的缓存文件
        cacheFileExisting(track)?.let { f ->
            Shared.cacheProgress.value = 1f
            playUri(Uri.fromFile(f), track)
            maybePrefetchNext(gen)
            return
        }
        // 3) 没 sourceId（Apple 榜单等）或本地歌丢了文件：直接换源匹配
        if (track.sourceId.isBlank() || track.source == Source.LOCAL) {
            fallback(original, gen, tried)
            return
        }
        // 4) 云端：立刻流播，同时按 streamMode 边下
        Shared.statusText.value = "正在获取播放地址…"
        val url = streamUrlFor(track)
        if (gen != Shared.generation) return
        if (url.isNullOrBlank()) { fallback(original, gen, tried); return }
        Shared.statusText.value = ""
        playUri(Uri.parse(url), track)
        startWatchdog(original, track, gen, tried)
        when (Shared.streamMode.value) {
            StreamMode.DOWNLOAD -> startSideDownload(track, url, gen, toLibrary = true)
            StreamMode.CACHE -> startSideDownload(track, url, gen, toLibrary = false)
            StreamMode.STREAM_ONLY -> Unit
        }
        maybePrefetchNext(gen)
    }

    private fun playUri(uri: Uri, track: Track) {
        val player = ensurePlayer()
        val item = MediaItem.Builder()
            .setUri(uri)
            .setMediaId(track.id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.displayTitle)
                    .setArtist(track.displayArtist)
                    .setAlbumTitle(track.displayAlbum)
                    .apply { track.coverUrl?.let { setArtworkUri(Uri.parse(it)) } }
                    .build()
            )
            .build()
        player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
    }

    /** 15 秒不出声（且用户没暂停）判定播不了，走换源。 */
    private fun startWatchdog(original: Track, track: Track, gen: Int, tried: Set<Source>) {
        Shared.watchdogJob?.cancel()
        Shared.watchdogJob = Shared.scope.launch {
            delay(15_000)
            if (gen != Shared.generation) return@launch
            val player = PlayerHolder.player ?: return@launch
            if (!player.playWhenReady) return@launch          // 用户自己暂停了，不算失败
            if (Shared.isPlaying.value) return@launch          // 已经出声
            if (player.playbackState == Player.STATE_READY && player.currentPosition > 0) return@launch
            fallback(original, gen, tried)
        }
    }

    /** 按音源优先级依次去私人服务器/Qobuz 搜同名同歌手，找到就播，找不到换另一家。 */
    private suspend fun fallback(original: Track, gen: Int, triedIn: Set<Source>) {
        if (Shared.fallbackActive) return  // 看门狗与 error 可能同时触发，只跑一轮换源
        Shared.fallbackActive = true
        var tried = triedIn
        // 没配置私人服务器/没登录 Qobuz 的直接跳过,不误报「没有」
        val usableOrder = Source.fallbackOrder(Shared.sourcePriority.value).filter {
            when (it) {
                Source.SUBSONIC -> Subsonic.isConfigured
                Source.QOBUZ -> Qobuz.isLoggedIn
                Source.LOCAL -> false
            }
        }
        while (true) {
            if (gen != Shared.generation) return
            val nextSource = usableOrder.firstOrNull { it !in tried }
            if (nextSource == null) { allSourcesFailed(original, gen); return }
            // 榜单歌第一次匹配:正在X找…;之后:X没有，正在换Y…
            // 普通歌播不了换源:X播不了，正在换Y…
            val prevTried = tried.lastOrNull()
            Shared.statusText.value = when {
                original.preferQobuz && prevTried == null ->
                    "正在${nextSource.label}找…"
                original.preferQobuz ->
                    "${prevTried!!.label}没有，正在换${nextSource.label}…"
                else -> "${original.source.label}播不了，正在换${nextSource.label}…"
            }
            val found = findInSource(nextSource, original)
            tried = tried + nextSource
            if (gen != Shared.generation) return
            if (found != null) {
                replaceQueueEntry(found)
                Shared.statusText.value =
                    if (original.preferQobuz) "已在${nextSource.label}找到"
                    else "${original.source.label}播不了，已换${nextSource.label}"
                resolveAndPlay(original, found, gen, tried)
                return
            }
        }
    }

    private suspend fun findFallback(original: Track, tried: MutableSet<Source>): Track? {
        for (src in Source.fallbackOrder(Shared.sourcePriority.value)) {
            if (src in tried) continue
            tried += src
            findInSource(src, original)?.let { return it }
        }
        return null
    }

    private suspend fun findInSource(src: Source, original: Track): Track? {
        if (src == Source.QOBUZ && !Qobuz.isLoggedIn) return null
        if (src == Source.SUBSONIC && !Subsonic.isConfigured) return null
        val query = "${original.title} ${original.artist}".trim()
        // 私人服务器没配置上面已跳过;配置了连不上给 6 秒短超时,不拖住换源
        val timeoutMs = if (src == Source.SUBSONIC) 6_000L else 15_000L
        val cands = withTimeoutOrNull(timeoutMs) {
            runCatching {
                when (src) {
                    Source.QOBUZ -> Qobuz.searchTracks(query)
                    Source.SUBSONIC -> Subsonic.search(query)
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
        if (Shared.consecutiveFailures >= 3 || !hasNext) {
            Shared.statusText.value = "私人服务器和 Qobuz 都没有「${original.title}」"
            PlayerHolder.player?.playWhenReady = false
            Shared.isPlaying.value = false
        } else {
            Shared.statusText.value = "「${original.title}」播不了，跳到下一首"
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
                var nxt = cur
                while (nxt == cur) nxt = q.indices.random()
                Shared.queueIndex.value = nxt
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

    // ------------------------------------------------------------------ 下载/缓存

    private fun startSideDownload(track: Track, url: String, gen: Int, toLibrary: Boolean) {
        Shared.downloadJob?.cancel()
        Shared.downloadJob = Shared.scope.launch {
            val dir = if (toLibrary) Library.musicDir(appContext) else Library.cacheDir(appContext)
            val path = downloadFile(track, url, dir, gen) { pct ->
                if (gen == Shared.generation) {
                    Shared.cacheProgress.value = pct
                    Shared.statusText.value =
                        if (toLibrary) "边听边下载 ${pctText(pct)}" else "边听边缓存 ${pctText(pct)}"
                }
            } ?: return@launch
            if (toLibrary) {
                Library.markDownloaded(appContext, track, path)
                Shared.onLibraryChanged?.invoke()
            }
            fetchLyricsToFile(track, path)
            // 下完若还在播这首，切本地文件续播（记住位置和播放状态）
            if (gen == Shared.generation && Shared.current.value?.id == track.id) {
                val player = PlayerHolder.player
                val pos = player?.currentPosition ?: 0
                val wasPlaying = player?.playWhenReady == true
                val localTrack = track.copy(localPath = path)
                replaceQueueEntry(localTrack)
                Shared.current.value = localTrack
                Shared.cacheProgress.value = 1f
                Shared.statusText.value = ""
                Shared.watchdogJob?.cancel()
                playUri(Uri.fromFile(File(path)), localTrack)
                if (pos > 0) player?.seekTo(pos)
                player?.playWhenReady = wasPlaying
            }
        }
    }

    /** 顺序模式预缓存下一首云端歌（不打扰当前播放的进度显示）。 */
    private fun maybePrefetchNext(gen: Int) {
        if (Shared.playMode.value != PlayMode.SEQUENTIAL) return
        if (Shared.streamMode.value == StreamMode.STREAM_ONLY) return
        val q = Shared.queue.value
        val next = q.getOrNull(Shared.queueIndex.value + 1) ?: return
        if (next.localPath != null || next.sourceId.isBlank() || next.preferQobuz) return
        if (Library.downloadedPath(appContext, next) != null) return
        if (cacheFileExisting(next) != null) return
        Shared.prefetchJob?.cancel()
        Shared.prefetchJob = Shared.scope.launch {
            delay(3_000)  // 让当前这首先跑起来，别抢带宽
            if (gen != Shared.generation) return@launch
            val url = streamUrlFor(next) ?: return@launch
            val toLibrary = Shared.streamMode.value == StreamMode.DOWNLOAD
            val dir = if (toLibrary) Library.musicDir(appContext) else Library.cacheDir(appContext)
            val path = downloadFile(next, url, dir, null, null) ?: return@launch
            if (toLibrary) {
                Library.markDownloaded(appContext, next, path)
                Shared.onLibraryChanged?.invoke()
            }
            fetchLyricsToFile(next, path)
        }
    }

    /**
     * 用 Net.client 下载到 dir，文件头校验防错误页（HTML/JSON 冒充音频）。
     * 成功返回最终文件路径，失败返回 null 并清掉半成品。
     */
    private suspend fun downloadFile(
        track: Track, url: String, dir: File, gen: Int?,
        onProgress: ((Float) -> Unit)?,
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            dir.mkdirs()
            val request = Request.Builder().url(url)
                .header("User-Agent", UA)
                .build()
            Net.client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val contentType = body.contentType()?.toString()?.lowercase() ?: ""
                if (contentType.contains("text/html") || contentType.contains("application/json")) {
                    return@use null
                }
                val total = body.contentLength()
                val input = body.byteStream()
                val head = ByteArray(16)
                var headLen = 0
                while (headLen < head.size) {
                    val n = input.read(head, headLen, head.size - headLen)
                    if (n < 0) break
                    headLen += n
                }
                val ext = sniffExt(head, headLen) ?: extFromUrlOrType(url, contentType)
                    ?: return@use null
                val finalFile = destFile(track, dir, ext)
                if (finalFile.exists() && finalFile.length() > 0) {
                    return@use finalFile.absolutePath
                }
                val part = File(dir, finalFile.name + ".part")
                var written = 0L
                var lastPct = -1
                FileOutputStream(part).use { out ->
                    out.write(head, 0, headLen); written += headLen
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); written += n
                        if (total > 0 && onProgress != null) {
                            val pct = (written * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                val f = written.toFloat() / total
                                withContext(Dispatchers.Main) { onProgress(f) }
                            }
                        }
                    }
                }
                if (written < 10_240) { part.delete(); return@use null }  // 太小，多半是错误页
                if (total > 0 && written < total) { part.delete(); return@use null }
                if (!part.renameTo(finalFile)) {
                    part.copyTo(finalFile, overwrite = true); part.delete()
                }
                finalFile.absolutePath
            }
        }.getOrNull()
    }

    private fun destFile(track: Track, dir: File, ext: String): File {
        // 缓存目录按 track.id 命名（便于命中查找）；音乐库按「歌手 - 歌名」命名，
        // 同名文件直接复用，避免重复下载堆文件。
        val isCache = dir == Library.cacheDir(appContext)
        val base = if (isCache) sanitize(track.id)
        else sanitize("${track.artist} - ${track.title}")
        return File(dir, "$base.$ext")
    }

    private fun cacheFileExisting(track: Track): File? {
        val dir = Library.cacheDir(appContext)
        val prefix = sanitize(track.id) + "."
        return dir.listFiles()?.firstOrNull {
            it.name.startsWith(prefix) && !it.name.endsWith(".part") && it.length() > 10_240
        }
    }

    private suspend fun fetchLyricsToFile(track: Track, audioPath: String) {
        runCatching {
            val lrcFile = File(audioPath.substringBeforeLast('.') + ".lrc")
            if (lrcFile.exists() && lrcFile.length() > 0) return
            val text = withTimeoutOrNull(15_000) {
                when (track.source) {
                    Source.QOBUZ -> Qobuz.lyrics(track)
                    Source.SUBSONIC -> Subsonic.lyrics(track)
                    Source.LOCAL -> null
                }
            }
            if (!text.isNullOrBlank()) {
                withContext(Dispatchers.IO) { lrcFile.writeText(text) }
            }
        }
    }

    private suspend fun streamUrlFor(track: Track): String? =
        withTimeoutOrNull(20_000) {
            runCatching {
                when (track.source) {
                    Source.QOBUZ -> if (Qobuz.isLoggedIn) Qobuz.streamUrl(track) else null
                    Source.SUBSONIC -> Subsonic.streamUrl(track)
                    Source.LOCAL -> null
                }
            }.getOrNull()
        }?.takeIf { it.isNotBlank() }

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
                if (Shared.statusText.value == "缓冲中…") Shared.statusText.value = ""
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
                }
                Player.STATE_BUFFERING -> {
                    if (Shared.statusText.value.isEmpty()) Shared.statusText.value = "缓冲中…"
                }
                Player.STATE_ENDED -> {
                    Shared.isPlaying.value = false
                    advance(manual = false)
                }
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val original = Shared.attemptOriginal ?: Shared.current.value ?: return
            val gen = Shared.generation
            Shared.scope.launch { fallback(original, gen, Shared.attemptTried) }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            attachEq(audioSessionId)
        }
    }

    private fun startPositionLoop() {
        if (Shared.positionJob?.isActive == true) return
        Shared.positionJob = Shared.scope.launch {
            while (isActive) {
                // player 已释放/状态异常时读位置会抛,吞掉这一轮,循环不能死更不能闪退
                runCatching {
                    val player = PlayerHolder.player
                    if (player != null && Shared.current.value != null) {
                    Shared.positionMs.value = player.currentPosition.coerceAtLeast(0)
                    if (player.duration > 0) Shared.durationMs.value = player.duration
                    // 纯流播时缓存段 = 已缓冲比例；边下时由下载进度驱动，不覆盖
                    val downloading = Shared.downloadJob?.isActive == true
                    if (!downloading && Shared.current.value?.localPath == null &&
                        player.duration > 0
                    ) {
                        Shared.cacheProgress.value =
                            (player.bufferedPosition.toFloat() / player.duration).coerceIn(0f, 1f)
                    }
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
            // 5 个 UI 频段映射到设备最接近的频段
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

    /** 文件头嗅探：认不出返回 null（多半是错误页）。 */
    private fun sniffExt(head: ByteArray, len: Int): String? {
        if (len < 4) return null
        fun s(from: Int, n: Int) = String(head, from, minOf(n, len - from), Charsets.US_ASCII)
        return when {
            s(0, 4) == "fLaC" -> "flac"
            s(0, 3) == "ID3" -> "mp3"
            s(0, 4) == "OggS" -> "ogg"
            s(0, 4) == "RIFF" -> "wav"
            s(0, 3) == "MAC" -> "ape"
            len >= 8 && s(4, 4) == "ftyp" -> "m4a"
            s(0, 4) == "DSD " || s(0, 3) == "FRM" -> "dsf"
            head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "mp3" // MP3/AAC 帧同步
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
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    }

    /** 跨引擎实例共享的状态（Activity 重建不丢队列）。 */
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
        val streamMode = MutableStateFlow(StreamMode.DOWNLOAD)
        val sourcePriority = MutableStateFlow(SourcePriority.SUBSONIC_FIRST)
        val statusText = MutableStateFlow("")
        val cacheProgress = MutableStateFlow(-1f)

        var generation = 0
        var consecutiveFailures = 0
        var attemptOriginal: Track? = null
        var attemptTried: Set<Source> = emptySet()
        var fallbackActive = false
        val shuffleHistory = ArrayDeque<Int>()

        var loadJob: Job? = null
        var downloadJob: Job? = null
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
 * 后台播放服务：只做 MediaSession 宿主。
 * player 来自 PlayerHolder（引擎建的那个）；若服务先被系统拉起则自建并放回 holder。
 * Media3 会据此自动发媒体通知、处理锁屏/蓝牙按键，播放时提升为前台服务。
 * Manifest 需声明（由工程层负责）：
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
            // player 归引擎所有时只释放 session；服务自建且引擎不在了才释放 player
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
