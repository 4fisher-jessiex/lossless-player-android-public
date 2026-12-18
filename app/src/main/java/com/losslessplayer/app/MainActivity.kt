package com.losslessplayer.app

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

// ---------------------------------------------------------------------- 主题

private val Orange = Color(0xFFF97316)
private val OrangeDeep = Color(0xFFEA580C)
private val OrangeSoft = Color(0xFFFDBA74)

@Composable
private fun LosslessTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) darkColorScheme(
        primary = Color(0xFFFB923C), onPrimary = Color(0xFF431407),
        primaryContainer = Color(0xFF7C2D12), onPrimaryContainer = Color(0xFFFFEDD5),
        secondary = OrangeSoft, background = Color(0xFF121110),
        surface = Color(0xFF1C1A18), surfaceVariant = Color(0xFF292524),
        onBackground = Color(0xFFF5F0EB), onSurface = Color(0xFFF5F0EB),
        onSurfaceVariant = Color(0xFFA8A29E), outline = Color(0xFF44403C),
    ) else lightColorScheme(
        primary = Orange, onPrimary = Color.White,
        primaryContainer = Color(0xFFFFEDD5), onPrimaryContainer = Color(0xFF7C2D12),
        secondary = OrangeDeep, background = Color(0xFFFFFBF7),
        surface = Color.White, surfaceVariant = Color(0xFFF5EFE9),
        onBackground = Color(0xFF1C1917), onSurface = Color(0xFF1C1917),
        onSurfaceVariant = Color(0xFF78716C), outline = Color(0xFFE7DDD3),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LosslessTheme { AppRoot() } }
    }
}

// ---------------------------------------------------------------------- 导航与状态

sealed interface Detail {
    data class CloudAlbum(val album: AlbumItem) : Detail
    data class CloudPlaylist(val playlist: PlaylistItem) : Detail
    data class CloudArtist(val artist: ArtistItem) : Detail
    data class LocalList(val title: String, val tracks: List<Track>) : Detail
    object SubsonicLibrary : Detail
}

/** 全 App 状态（不用 ViewModel 依赖，remember 住即可；播放状态在引擎里，旋转不丢）。 */
class AppVm(val context: Context) {
    val engine = PlayerEngine(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var tab by mutableIntStateOf(0)
    var detail by mutableStateOf<Detail?>(null)
    var showNowPlaying by mutableStateOf(false)
    var showSettings by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)

    var localTracks by mutableStateOf<List<Track>>(emptyList())
    var localLoading by mutableStateOf(false)
    var enriching by mutableStateOf(false)

    var discover by mutableStateOf<List<DiscoverSection>>(emptyList())
    var discoverLoading by mutableStateOf(false)
    var discoverDone by mutableStateOf(false)

    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var searchLoading by mutableStateOf(false)
    var searchResults by mutableStateOf<Map<Source, List<Track>>>(emptyMap())
    var localResults by mutableStateOf<List<Track>>(emptyList())
    var expanded by mutableStateOf<Set<String>>(emptySet())

    /** 下载/补全后自增，驱动已下载勾与封面刷新。 */
    var libraryTick by mutableIntStateOf(0)
    var downloading by mutableStateOf<Set<String>>(emptySet())
    var qobuzLoggedIn by mutableStateOf(false)
    var subsonicConfigured by mutableStateOf(false)

    /** 迷你播放栏展开态:false=左下角小胶囊,true=整条居中。只在歌曲页显示。 */
    var miniExpanded by mutableStateOf(false)

    private var searchSeq = 0
    private var debounceJob: Job? = null

    init {
        // 两个音源初始化各自兜底:任一旧数据/加密存储出问题只影响该音源,不闪退
        runCatching { Qobuz.init(context) }
        runCatching { Subsonic.init(context) }
        qobuzLoggedIn = runCatching { Qobuz.isLoggedIn }.getOrDefault(false)
        subsonicConfigured = runCatching { Subsonic.isConfigured }.getOrDefault(false)
        engine.onLibraryChanged = {
            libraryTick++
            refreshLocal(quiet = true)
        }
        refreshLocal()
        loadDiscover()
    }

    fun refreshLocal(quiet: Boolean = false) {
        scope.launch {
            if (!quiet) localLoading = true
            localTracks = runCatching { Library.scan(context) }.getOrDefault(emptyList())
            localLoading = false
        }
    }

    fun loadDiscover(force: Boolean = false) {
        if (discoverLoading || (discoverDone && !force)) return
        discoverLoading = true
        if (force) discover = emptyList()
        scope.launch {
            runCatching {
                Discover.load { section ->
                    // 逐个上屏：同名板块替换，否则追加
                    discover = discover.filter {
                        it.title != section.title || it.subtitle != section.subtitle
                    } + section
                }
            }
            discoverLoading = false
            discoverDone = true
        }
    }

    fun onQueryChange(q: String) {
        if (q.isNotBlank()) miniExpanded = false  // 搜索时迷你条折回左下角
        query = q
        debounceJob?.cancel()
        if (q.isBlank()) {
            searching = false
            searchResults = emptyMap()
            localResults = emptyList()
            expanded = emptySet()
            return
        }
        debounceJob = scope.launch { delay(600); search(q) }
    }

    fun search(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        searching = true
        searchLoading = true
        expanded = emptySet()
        searchResults = emptyMap()
        localResults = localTracks.filter {
            it.title.contains(query, true) || it.artist.contains(query, true) ||
                it.album.contains(query, true)
        }
        val seq = ++searchSeq
        scope.launch {
            coroutineScope {
                val jobs = mutableListOf<Job>()
                fun add(source: Source, block: suspend () -> List<Track>) {
                    jobs += launch {
                        val r = runCatching { block() }.getOrDefault(emptyList())
                        if (seq == searchSeq) searchResults = searchResults + (source to r)
                    }
                }
                // 在线音源只剩私人服务器 + Qobuz
                if (subsonicConfigured) add(Source.SUBSONIC) { Subsonic.search(query) }
                if (qobuzLoggedIn) add(Source.QOBUZ) { Qobuz.searchTracks(query) }
                jobs.forEach { it.join() }
            }
            if (seq == searchSeq) searchLoading = false
        }
    }

    fun isDownloaded(track: Track): Boolean {
        libraryTick // 订阅刷新
        return track.localPath != null || Library.isDownloaded(context, track)
    }

    fun download(track: Track) {
        if (track.id in downloading) return
        downloading = downloading + track.id
        scope.launch {
            val ok = runCatching { engine.downloadOnly(track) }.getOrDefault(false)
            downloading = downloading - track.id
            libraryTick++
            message = if (ok) "已下载「${track.title}」进音乐库" else "「${track.title}」下载失败，换个音源试试"
            if (ok) refreshLocal(quiet = true)
        }
    }

    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val n = runCatching { Library.importUris(context, uris) }.getOrDefault(0)
            libraryTick++
            refreshLocal(quiet = true)
            message = if (n > 0) "导入了 $n 首" else "没导入成功，换个文件试试"
        }
    }

    fun deleteLocal(track: Track) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { Library.delete(track) }.getOrDefault(false) }
            libraryTick++
            refreshLocal(quiet = true)
            message = if (ok) "已删除「${track.title}」" else "删除失败"
        }
    }

    fun enrichOne(track: Track) {
        scope.launch {
            runCatching { Matcher.enrich(track, Library.coversDir(context)) }
            libraryTick++
            message = "已补全「${track.title}」的封面歌词"
        }
    }

    fun enrichAll() {
        if (enriching) return
        enriching = true
        scope.launch {
            var done = 0
            for (t in localTracks) {
                runCatching { Matcher.enrich(t, Library.coversDir(context)) }
                done++
                if (done % 5 == 0) libraryTick++
            }
            libraryTick++
            enriching = false
            message = "补全完成，共处理 $done 首"
        }
    }
}

// ---------------------------------------------------------------------- 封面加载器（无 Coil，自己写）

private object CoverCache {
    private val cache = object : LruCache<String, Bitmap>(48 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) { cache.put(key, bmp) }
}

private fun decodeSampled(bytes: ByteArray, maxPx: Int = 640): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxPx || bounds.outHeight / sample > maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

private fun decodeSampledFile(file: File, maxPx: Int = 640): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxPx || bounds.outHeight / sample > maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.absolutePath, opts)
}

private suspend fun loadTrackCover(context: Context, track: Track): Bitmap? {
    val key = "track:" + track.id + ":" + (track.coverUrl ?: "")
    CoverCache.get(key)?.let { return it }
    val bmp = withContext(Dispatchers.IO) {
        runCatching {
            // 1) 补全落盘的封面文件
            Matcher.coverFileFor(track, Library.coversDir(context))
                ?.takeIf { it.exists() && it.length() > 0 }
                ?.let { decodeSampledFile(it) }
                // 2) 本地文件内嵌封面
                ?: track.localPath?.let { path ->
                    val r = MediaMetadataRetriever()
                    try {
                        r.setDataSource(path)
                        r.embeddedPicture?.let { decodeSampled(it) }
                    } finally { runCatching { r.release() } }
                }
                // 3) 远程封面
                ?: track.coverUrl?.let { loadRemoteBitmap(it) }
        }.getOrNull()
    }
    if (bmp != null) CoverCache.put(key, bmp)
    return bmp
}

private suspend fun loadUrlCover(url: String?): Bitmap? {
    if (url.isNullOrBlank()) return null
    CoverCache.get("url:$url")?.let { return it }
    val bmp = withContext(Dispatchers.IO) { runCatching { loadRemoteBitmap(url) }.getOrNull() }
    if (bmp != null) CoverCache.put("url:$url", bmp)
    return bmp
}

private fun loadRemoteBitmap(url: String): Bitmap? {
    val req = Request.Builder().url(url)
        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile")
        .build()
    Net.client.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return null
        val bytes = resp.body?.bytes() ?: return null
        if (bytes.size > 8 * 1024 * 1024) return null
        return decodeSampled(bytes)
    }
}

@Composable
private fun CoverImage(
    track: Track?,
    modifier: Modifier = Modifier,
    cornerDp: Int = 8,
    refreshTick: Int = 0,
) {
    val context = LocalContext.current
    var bitmap by remember(track?.id, track?.coverUrl, refreshTick) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(track?.id, track?.coverUrl, refreshTick) {
        bitmap = track?.let { loadTrackCover(context, it) }
    }
    CoverBox(bitmap, track?.title ?: "♪", modifier, cornerDp)
}

@Composable
private fun CoverImageUrl(
    url: String?,
    title: String,
    modifier: Modifier = Modifier,
    cornerDp: Int = 8,
) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) { bitmap = loadUrlCover(url) }
    CoverBox(bitmap, title, modifier, cornerDp)
}

@Composable
private fun CoverBox(bitmap: Bitmap?, title: String, modifier: Modifier, cornerDp: Int) {
    Box(
        modifier
            .clip(RoundedCornerShape(cornerDp.dp))
            .background(
                Brush.linearGradient(listOf(OrangeSoft, Orange, OrangeDeep))
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap.asImageBitmap(), contentDescription = title,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
        } else {
            Text(
                title.trim().firstOrNull()?.toString() ?: "♪",
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp,
            )
        }
    }
}

// ---------------------------------------------------------------------- LRC

private data class LrcLine(val timeMs: Long, val text: String)

private fun parseLrc(text: String): List<LrcLine> {
    val tag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    val out = mutableListOf<LrcLine>()
    for (raw in text.lineSequence()) {
        val matches = tag.findAll(raw).toList()
        if (matches.isEmpty()) continue
        val content = raw.replace(tag, "").trim()
        for (m in matches) {
            val min = m.groupValues[1].toLongOrNull() ?: continue
            val sec = m.groupValues[2].toLongOrNull() ?: continue
            val frac = m.groupValues[3]
            val ms = when (frac.length) {
                0 -> 0L
                1 -> frac.toLong() * 100
                2 -> frac.toLong() * 10
                else -> frac.take(3).toLong()
            }
            out += LrcLine(min * 60_000 + sec * 1000 + ms, content)
        }
    }
    return out.sortedBy { it.timeMs }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    else -> "%.2f GB".format(bytes / 1024.0 / 1024 / 1024)
}

// ---------------------------------------------------------------------- 根布局

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    val vm = remember { AppVm(context.applicationContext) }
    val snackbar = remember { SnackbarHostState() }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }
    LaunchedEffect(vm.message) {
        vm.message?.let { snackbar.showSnackbar(it); vm.message = null }
    }
    BackHandler(
        enabled = vm.showNowPlaying || vm.detail != null || vm.showSettings || vm.searching
    ) {
        when {
            vm.showNowPlaying -> vm.showNowPlaying = false
            vm.detail != null -> vm.detail = null
            vm.showSettings -> vm.showSettings = false
            vm.searching -> vm.onQueryChange("")
        }
    }

    if (vm.showNowPlaying) {
        NowPlayingScreen(vm)
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Column {
                // 迷你播放栏只在歌曲页显示,其他界面隐身(同 iOS)
                if (vm.tab == 0 && vm.detail == null && !vm.showSettings) {
                    MiniPlayer(vm)
                }
                NavigationBar {
                    val tabs = listOf("♪" to "歌曲", "▦" to "专辑", "♟" to "歌手", "↓" to "Qobuz")
                    tabs.forEachIndexed { i, (icon, label) ->
                        NavigationBarItem(
                            selected = vm.tab == i && vm.detail == null && !vm.showSettings,
                            onClick = { vm.tab = i; vm.detail = null; vm.showSettings = false },
                            icon = { Text(icon, fontSize = 20.sp) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                vm.showSettings -> SettingsScreen(vm)
                vm.detail != null -> DetailScreen(vm, vm.detail!!)
                vm.tab == 0 -> HomeScreen(vm)
                vm.tab == 1 -> AlbumsScreen(vm)
                vm.tab == 2 -> ArtistsScreen(vm)
                else -> QobuzScreen(vm)
            }
        }
    }
}

@Composable
private fun MiniPlayer(vm: AppVm) {
    val current by vm.engine.current.collectAsState()
    val playing by vm.engine.isPlaying.collectAsState()
    val position by vm.engine.positionMs.collectAsState()
    val duration by vm.engine.durationMs.collectAsState()
    val status by vm.engine.statusText.collectAsState()
    val track = current
    val frac = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f

    // 切歌短暂展开;换源/找歌中保持展开;其余 4 秒闲置自动折回左下角
    // LaunchedEffect 必须在 early return 之前,避免有歌/无歌切换时组合结构错位
    LaunchedEffect(track?.id) { if (track != null) vm.miniExpanded = true }
    LaunchedEffect(vm.miniExpanded, track?.id, status) {
        if (track == null || !vm.miniExpanded) return@LaunchedEffect
        if (status.contains("正在") && (status.contains("找") || status.contains("换"))) {
            return@LaunchedEffect
        }
        delay(4_000)
        vm.miniExpanded = false
    }
    if (track == null) return

    Box(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
        contentAlignment = if (vm.miniExpanded) Alignment.Center else Alignment.CenterStart,
    ) {
        if (!vm.miniExpanded) {
            // 折叠:左下角小胶囊(封面带橙色进度环 + 播放/暂停),点胶囊展开
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 6.dp,
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier.width(96.dp).height(52.dp)
                    .animateContentSize()
                    .clickable { vm.miniExpanded = true },
            ) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            progress = frac,
                            modifier = Modifier.size(40.dp),
                            color = Orange,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            strokeWidth = 3.dp,
                        )
                        CoverImage(track, Modifier.size(32.dp), cornerDp = 16,
                            refreshTick = vm.libraryTick)
                    }
                    IconButton(onClick = { vm.engine.toggle() }) {
                        Text(if (playing) "❚❚" else "▶", fontSize = 18.sp, color = Orange)
                    }
                }
            }
        } else {
            // 展开:整条居中,紧贴底部导航栏上沿(只留 6dp 缝),点条身进正在播放
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 6.dp,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(64.dp)
                    .animateContentSize()
                    .clickable { vm.showNowPlaying = true },
            ) {
                Column {
                    Row(
                        Modifier.weight(1f).fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoverImage(track, Modifier.size(44.dp), cornerDp = 8,
                            refreshTick = vm.libraryTick)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(track.displayTitle, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text(
                                if (status.isNotBlank()) status else track.displayArtist,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                                color = if (status.isNotBlank()) Orange
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { vm.engine.toggle() }) {
                            Text(if (playing) "❚❚" else "▶", fontSize = 20.sp, color = Orange)
                        }
                        IconButton(onClick = { vm.engine.next() }) {
                            Text("⏭", fontSize = 18.sp)
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(2.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant)) {
                        Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Orange))
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- 通用组件

@Composable
private fun PageHeader(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Text("←", fontSize = 22.sp) }
        Text(title, fontSize = 19.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SectionHeader(title: String, subtitle: String = "", action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotBlank()) {
                Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        action?.invoke()
    }
}

@Composable
private fun SmallChip(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(4.dp),
    ) {
        Text(text, fontSize = 10.sp, color = color,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
    }
}

@Composable
private fun TrackRow(
    vm: AppVm,
    track: Track,
    queueTracks: List<Track>,
    index: Int,
    showDownload: Boolean = true,
    numberLabel: String? = null,
    menu: (@Composable () -> Unit)? = null,
) {
    val current by vm.engine.current.collectAsState()
    // 榜单歌实播的是匹配到的 Qobuz/兜底版本,id 与榜单条目不同,按歌名+歌手认当前行
    val cur = current
    val isCurrent = cur?.id == track.id || (track.preferQobuz && cur != null &&
        NameMatch.norm(cur.title) == NameMatch.norm(track.title) &&
        NameMatch.norm(cur.artist) == NameMatch.norm(track.artist))
    Row(
        Modifier.fillMaxWidth()
            .clickable { vm.engine.play(queueTracks, index) }
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (numberLabel != null) {
            Text(numberLabel, fontSize = 13.sp, modifier = Modifier.width(28.dp),
                color = if (isCurrent) Orange else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal)
        }
        CoverImage(track, Modifier.size(48.dp), refreshTick = vm.libraryTick)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (isCurrent) "♪ ${track.displayTitle}" else track.displayTitle,
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                color = if (isCurrent) Orange else MaterialTheme.colorScheme.onSurface,
            )
            Text("${track.displayArtist} · ${track.displayAlbum}", maxLines = 1,
                overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 2.dp)) {
                SmallChip(track.source.label)
                if (track.quality.isNotBlank()) SmallChip(track.quality, Orange)
                if (track.vip) SmallChip("VIP", Color(0xFFDC2626))
            }
        }
        if (track.durationSec > 0) {
            Text(formatTime(track.durationSec), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showDownload && track.source != Source.LOCAL) {
            when {
                vm.isDownloaded(track) ->
                    Text("✓", color = Orange, fontSize = 18.sp,
                        modifier = Modifier.padding(start = 10.dp))
                track.id in vm.downloading ->
                    CircularProgressIndicator(Modifier.padding(start = 10.dp).size(18.dp),
                        strokeWidth = 2.dp, color = Orange)
                else -> IconButton(onClick = { vm.download(track) }) {
                    Text("⬇", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        menu?.invoke()
    }
}

@Composable
private fun EmptyCard(title: String, body: String, buttonText: String? = null, onButton: (() -> Unit)? = null) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(6.dp))
            Text(body, fontSize = 13.sp, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (buttonText != null && onButton != null) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = onButton) { Text(buttonText) }
            }
        }
    }
}

// ---------------------------------------------------------------------- 歌曲页（首页）

@Composable
private fun HomeScreen(vm: AppVm) {
    val sourcePriority by vm.engine.sourcePriority.collectAsState()
    val listState = rememberLazyListState()
    // 滚动时迷你条折回左下角(同 iOS)
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) vm.miniExpanded = false
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> vm.importUris(uris) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("无损播放器", fontSize = 22.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            IconButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                Text("＋", fontSize = 22.sp)
            }
            IconButton(onClick = { vm.enrichAll() }) {
                if (vm.enriching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
                else Text("✦", fontSize = 19.sp)
            }
            IconButton(onClick = { vm.refreshLocal(); vm.loadDiscover(force = true) }) {
                Text("↻", fontSize = 20.sp)
            }
            IconButton(onClick = { vm.showSettings = true }) {
                Text("⚙", fontSize = 20.sp)
            }
        }
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.onQueryChange(it) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                .onFocusChanged { if (it.isFocused) vm.miniExpanded = false },
            placeholder = { Text("搜歌名或歌手，本地/私人服务器/Qobuz 一起搜") },
            leadingIcon = { Text("🔍", fontSize = 15.sp) },
            trailingIcon = if (vm.query.isNotEmpty()) {
                { IconButton(onClick = { vm.onQueryChange("") }) { Text("✕") } }
            } else null,
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { vm.search(vm.query) }),
        )

        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            if (vm.searching) {
                item {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (vm.searchLoading) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Orange)
                            Spacer(Modifier.width(8.dp))
                            Text("正在搜索…", fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Text("点歌直接播，播不了按音源优先级换另一家", fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                searchSectionItems(vm, "local", "本地", vm.localResults, showDownload = false)
                // 私人服务器与 Qobuz 分区按音源优先级排
                for (src in sourcePriority.order) {
                    when (src) {
                        Source.SUBSONIC -> if (vm.subsonicConfigured) {
                            searchSectionItems(vm, "subsonic", Source.SUBSONIC.label,
                                vm.searchResults[Source.SUBSONIC])
                        }
                        Source.QOBUZ -> if (vm.qobuzLoggedIn) {
                            searchSectionItems(vm, "qobuz", "Qobuz",
                                vm.searchResults[Source.QOBUZ])
                        } else {
                            item(key = "search-qobuz-login") {
                                Card(
                                    Modifier.fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 6.dp)
                                        .clickable { vm.tab = 3 },
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer),
                                ) {
                                    Text("登录 Qobuz 后可以搜无损歌曲，点这里去登录",
                                        Modifier.padding(14.dp), fontSize = 14.sp)
                                }
                            }
                        }
                        Source.LOCAL -> Unit
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            } else {
                // 私人服务器入口
                if (vm.subsonicConfigured) {
                    item {
                        Card(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                                .clickable { vm.detail = Detail.SubsonicLibrary },
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer),
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("🖥", fontSize = 24.sp)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("私人服务器", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                    Text(
                                        if (Subsonic.serverInfo.isNotBlank())
                                            "${Subsonic.serverInfo} · 浏览你的曲库" else "浏览你的曲库",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("›", fontSize = 22.sp)
                            }
                        }
                    }
                }
                if (!vm.qobuzLoggedIn) {
                    item {
                        Card(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                                .clickable { vm.tab = 3 },
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Text("登录 Qobuz 看官方推荐", fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(4.dp))
                                Text("点这里去 Qobuz 页填一次 token；在线音源只有私人服务器和 Qobuz，点歌按音源优先级找。",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                // 发现板块
                if (vm.discoverLoading && vm.discover.isEmpty()) {
                    item {
                        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
                            Spacer(Modifier.width(10.dp))
                            Text("正在加载推荐和榜单…", fontSize = 14.sp)
                        }
                    }
                }
                for (section in vm.discover) {
                    item(key = "disc-head-${section.title}-${section.subtitle}") {
                        SectionHeader(section.title, section.subtitle)
                    }
                    if (section.albums.isNotEmpty() || section.playlists.isNotEmpty()) {
                        item(key = "disc-row-${section.title}-${section.subtitle}") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(section.albums) { album ->
                                    AlbumCard(album.coverUrl, album.title, album.artist) {
                                        vm.detail = Detail.CloudAlbum(album)
                                    }
                                }
                                items(section.playlists) { playlist ->
                                    AlbumCard(playlist.coverUrl, playlist.title,
                                        if (playlist.trackCount > 0) "${playlist.trackCount} 首" else "歌单") {
                                        vm.detail = Detail.CloudPlaylist(playlist)
                                    }
                                }
                            }
                        }
                    }
                    if (section.tracks.isNotEmpty()) {
                        val shown = section.tracks.take(10)
                        itemsIndexed(shown, key = { i, t -> "disc-${section.title}-${section.subtitle}-$i-${t.id}" }) { i, t ->
                            TrackRow(vm, t, section.tracks, i, numberLabel = "${i + 1}")
                        }
                    }
                }
                if (vm.discoverDone && vm.discover.isEmpty() && !vm.discoverLoading) {
                    item {
                        EmptyCard("推荐和榜单都没加载出来", "检查网络后点右上角 ↻ 重新加载。",
                            "重新加载") { vm.loadDiscover(force = true) }
                    }
                }
                // 我的音乐
                item {
                    SectionHeader("我的音乐", "${vm.localTracks.size} 首") {
                        if (vm.localLoading) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Orange)
                        }
                    }
                }
                if (vm.localTracks.isEmpty() && !vm.localLoading) {
                    item {
                        EmptyCard(
                            "还没有本地歌曲",
                            "点右上角 ＋ 导入音乐文件（FLAC / MP3 / APE / DSD 等都行）。\n也可以直接搜歌、点上面的榜单边听边下。",
                            "导入音乐",
                        ) { importLauncher.launch(arrayOf("*/*")) }
                    }
                }
                itemsIndexed(vm.localTracks, key = { _, t -> "local-${t.id}" }) { i, t ->
                    var menuOpen by remember(t.id) { mutableStateOf(false) }
                    TrackRow(vm, t, vm.localTracks, i, showDownload = false) {
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Text("⋮", fontSize = 18.sp) }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text("补全封面歌词") },
                                    onClick = { menuOpen = false; vm.enrichOne(t) },
                                )
                                DropdownMenuItem(
                                    text = { Text("删除", color = Color(0xFFDC2626)) },
                                    onClick = { menuOpen = false; vm.deleteLocal(t) },
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun AlbumCard(coverUrl: String?, title: String, subtitle: String, onClick: () -> Unit) {
    Column(Modifier.width(132.dp).clickable { onClick() }) {
        CoverImageUrl(coverUrl, title, Modifier.size(132.dp), cornerDp = 10)
        Spacer(Modifier.height(6.dp))
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 搜索分区：每区先 8 首，可展开。tracks=null 表示还没回来。 */
private fun androidx.compose.foundation.lazy.LazyListScope.searchSectionItems(
    vm: AppVm, key: String, label: String, tracks: List<Track>?, showDownload: Boolean = true,
) {
    if (tracks == null) {
        item(key = "search-loading-$key") {
            SectionHeader(label, "搜索中…")
        }
        return
    }
    if (tracks.isEmpty()) {
        item(key = "search-empty-$key") { SectionHeader(label, "没有结果") }
        return
    }
    val isExpanded = key in vm.expanded
    val shown = if (isExpanded) tracks else tracks.take(8)
    item(key = "search-head-$key") {
        SectionHeader(label, "${tracks.size} 首") {
            if (tracks.size > 8) {
                TextButton(onClick = {
                    vm.expanded = if (isExpanded) vm.expanded - key else vm.expanded + key
                }) { Text(if (isExpanded) "收起" else "展开全部") }
            }
        }
    }
    itemsIndexed(shown, key = { i, t -> "search-$key-$i-${t.id}" }) { i, t ->
        TrackRow(vm, t, tracks, i, showDownload = showDownload)
    }
}

// ---------------------------------------------------------------------- 专辑 / 歌手（本地）

@Composable
private fun AlbumsScreen(vm: AppVm) {
    val albums = remember(vm.localTracks) {
        vm.localTracks.groupBy { it.album }.entries
            .sortedBy { it.key.lowercase() }
    }
    Column(Modifier.fillMaxSize()) {
        Text("专辑", fontSize = 22.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 8.dp))
        if (albums.isEmpty()) {
            EmptyCard("还没有专辑", "导入或下载歌曲后，这里按专辑排成墙。")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                gridItems(albums) { (name, tracks) ->
                    Column(Modifier.clickable {
                        vm.detail = Detail.LocalList(name, tracks)
                    }) {
                        CoverImage(tracks.first(), Modifier.fillMaxWidth().aspectRatio(1f),
                            cornerDp = 12, refreshTick = vm.libraryTick)
                        Spacer(Modifier.height(6.dp))
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("${tracks.first().artist} · ${tracks.size} 首", maxLines = 1,
                            overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistsScreen(vm: AppVm) {
    val artists = remember(vm.localTracks) {
        vm.localTracks.groupBy { it.artist }.entries
            .sortedBy { it.key.lowercase() }
    }
    Column(Modifier.fillMaxSize()) {
        Text("歌手", fontSize = 22.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 8.dp))
        if (artists.isEmpty()) {
            EmptyCard("还没有歌手", "导入或下载歌曲后，这里按歌手列出来。")
        } else {
            LazyColumn {
                items(artists, key = { it.key }) { (name, tracks) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { vm.detail = Detail.LocalList(name, tracks) }
                            .padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(48.dp).clip(CircleShape)
                                .background(Brush.linearGradient(listOf(OrangeSoft, OrangeDeep))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(name.trim().firstOrNull()?.toString() ?: "♪",
                                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
                            Text("${tracks.size} 首 · ${tracks.map { it.album }.distinct().size} 张专辑",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("›", fontSize = 20.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- Qobuz 页

@Composable
private fun QobuzScreen(vm: AppVm) {
    val scope = rememberCoroutineScope()
    var userId by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var loggingIn by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var category by remember { mutableIntStateOf(0) } // 0全部 1歌曲 2歌手 3专辑 4歌单
    var result by remember { mutableStateOf<QSearch?>(null) }
    var searching by remember { mutableStateOf(false) }

    fun doSearch() {
        if (query.isBlank() || searching) return
        searching = true
        scope.launch {
            result = runCatching { Qobuz.searchAll(query.trim()) }.getOrNull()
            searching = false
            if (result == null) vm.message = "Qobuz 搜索失败，检查网络或登录状态"
        }
    }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Text("Qobuz", fontSize = 22.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 8.dp))
        }
        if (!vm.qobuzLoggedIn) {
            item {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(Modifier.padding(18.dp)) {
                        Text("未登录", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text("先登录，再搜索下载无损歌曲", fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (Qobuz.builtIn) {
                            Spacer(Modifier.height(8.dp))
                            Text("已内置登录账号，但当前没登上，填下面的表单或稍后重试。",
                                fontSize = 12.sp, color = Orange)
                        }
                        Spacer(Modifier.height(14.dp))
                        OutlinedTextField(userId, { userId = it }, Modifier.fillMaxWidth(),
                            label = { Text("USER_ID") }, singleLine = true)
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(),
                            label = { Text("token") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation())
                        Spacer(Modifier.height(14.dp))
                        Button(
                            onClick = {
                                loggingIn = true
                                scope.launch {
                                    val r = Qobuz.login(userId.trim(), token.trim())
                                    loggingIn = false
                                    r.onSuccess {
                                        vm.qobuzLoggedIn = true
                                        vm.message = "Qobuz 登录成功"
                                        vm.loadDiscover(force = true)
                                    }.onFailure {
                                        vm.message = "登录失败：${it.message ?: "检查 USER_ID 和 token"}"
                                    }
                                }
                            },
                            enabled = !loggingIn && userId.isNotBlank() && token.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (loggingIn) "登录中…" else "登录") }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "用 Qobuz 下载器里同一个 token 就行。邮箱密码登录已被 Qobuz 停用，只能用 token：" +
                                "在浏览器里登录 play.qobuz.com，开发者工具 → Application → Local Storage → " +
                                "localuser 里找 USER_ID 和 token。填一次就存好，下次自动登录，只存在你自己手机上。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            item {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (Qobuz.builtIn) "已内置登录" else "已登录",
                                fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text("可以搜索下载了，下完直接进音乐库", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = {
                            Qobuz.logout(); vm.qobuzLoggedIn = false; result = null
                        }) { Text("退出 / 更换账号") }
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        query, { query = it }, Modifier.weight(1f),
                        placeholder = { Text("搜歌曲 / 歌手 / 专辑 / 歌单") },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                    )
                    Spacer(Modifier.width(10.dp))
                    Button(onClick = { doSearch() }, enabled = !searching) {
                        Text(if (searching) "搜…" else "搜索")
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("全部", "歌曲", "歌手", "专辑", "歌单").forEachIndexed { i, label ->
                        SegmentChip(label, category == i) { category = i }
                    }
                }
            }
            val r = result
            if (searching) {
                item {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
                        Spacer(Modifier.width(10.dp))
                        Text("正在搜索…")
                    }
                }
            } else if (r != null) {
                if (category == 0 || category == 1) {
                    item { SectionHeader("歌曲", "${r.tracks.size} 首") }
                    if (r.tracks.isEmpty()) item { HintText("没有搜到歌曲") }
                    itemsIndexed(r.tracks, key = { i, t -> "q-track-$i-${t.id}" }) { i, t ->
                        TrackRow(vm, t, r.tracks, i)
                    }
                }
                if (category == 0 || category == 2) {
                    item { SectionHeader("歌手", "${r.artists.size} 位") }
                    if (r.artists.isEmpty()) item { HintText("没有搜到歌手") }
                    items(r.artists, key = { "q-artist-${it.id}" }) { a ->
                        CloudRow(a.coverUrl, a.name,
                            if (a.albumCount > 0) "${a.albumCount} 张专辑" else "歌手", circle = true) {
                            vm.detail = Detail.CloudArtist(a)
                        }
                    }
                }
                if (category == 0 || category == 3) {
                    item { SectionHeader("专辑", "${r.albums.size} 张") }
                    if (r.albums.isEmpty()) item { HintText("没有搜到专辑") }
                    items(r.albums, key = { "q-album-${it.id}" }) { a ->
                        CloudRow(a.coverUrl, a.title,
                            listOf(a.artist, a.year).filter { it.isNotBlank() }.joinToString(" · ")) {
                            vm.detail = Detail.CloudAlbum(a)
                        }
                    }
                }
                if (category == 0 || category == 4) {
                    item { SectionHeader("歌单", "${r.playlists.size} 个") }
                    if (r.playlists.isEmpty()) item { HintText("没有搜到歌单") }
                    items(r.playlists, key = { "q-playlist-${it.id}" }) { p ->
                        CloudRow(p.coverUrl, p.title,
                            if (p.trackCount > 0) "${p.trackCount} 首" else "歌单") {
                            vm.detail = Detail.CloudPlaylist(p)
                        }
                    }
                }
            } else {
                item { HintText("搜一下，点曲目直接边听边下 FLAC 最高音质。") }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun SegmentChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) Orange else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50),
        modifier = Modifier.clickable { onClick() },
    ) {
        Text(label, fontSize = 13.sp,
            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
    }
}

@Composable
private fun HintText(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

@Composable
private fun CloudRow(
    coverUrl: String?, title: String, subtitle: String,
    circle: Boolean = false, onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (circle) {
            Box(Modifier.size(48.dp).clip(CircleShape)) {
                CoverImageUrl(coverUrl, title, Modifier.fillMaxSize(), cornerDp = 24)
            }
        } else {
            CoverImageUrl(coverUrl, title, Modifier.size(48.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
            Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------------- 详情页

@Composable
private fun DetailScreen(vm: AppVm, detail: Detail) {
    when (detail) {
        is Detail.LocalList -> Column(Modifier.fillMaxSize()) {
            PageHeader(detail.title) { vm.detail = null }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Button(onClick = { vm.engine.play(detail.tracks, 0) },
                    enabled = detail.tracks.isNotEmpty()) { Text("▶ 播放全部") }
                Spacer(Modifier.width(10.dp))
                Text("${detail.tracks.size} 首", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterVertically))
            }
            LazyColumn {
                itemsIndexed(detail.tracks, key = { i, t -> "detail-local-$i-${t.id}" }) { i, t ->
                    TrackRow(vm, t, detail.tracks, i, numberLabel = "${i + 1}")
                }
            }
        }
        is Detail.CloudAlbum -> CloudTracksDetail(
            vm, title = detail.album.title, subtitle = detail.album.artist,
            coverUrl = detail.album.coverUrl, loadKey = "album-${detail.album.source}-${detail.album.id}",
            loader = {
                if (detail.album.source == Source.SUBSONIC) Subsonic.albumTracks(detail.album.id)
                else Qobuz.albumTracks(detail.album.id)
            },
        )
        is Detail.CloudPlaylist -> CloudTracksDetail(
            vm, title = detail.playlist.title, subtitle = "歌单",
            coverUrl = detail.playlist.coverUrl, loadKey = "playlist-${detail.playlist.id}",
            loader = { Qobuz.playlistTracks(detail.playlist.id) },
        )
        is Detail.CloudArtist -> CloudArtistDetail(vm, detail.artist)
        is Detail.SubsonicLibrary -> SubsonicLibraryScreen(vm)
    }
}

@Composable
private fun CloudTracksDetail(
    vm: AppVm, title: String, subtitle: String, coverUrl: String?,
    loadKey: String, loader: suspend () -> List<Track>,
) {
    val scope = rememberCoroutineScope()
    var tracks by remember(loadKey) { mutableStateOf<List<Track>?>(null) }
    var failed by remember(loadKey) { mutableStateOf(false) }
    var reloadTick by remember(loadKey) { mutableIntStateOf(0) }
    var downloadAllText by remember(loadKey) { mutableStateOf<String?>(null) }

    LaunchedEffect(loadKey, reloadTick) {
        tracks = null; failed = false
        val r = runCatching { loader() }.getOrNull()
        if (r == null) failed = true else tracks = r
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(title) { vm.detail = null }
        LazyColumn {
            item {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    CoverImageUrl(coverUrl, title, Modifier.size(96.dp), cornerDp = 12)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(title, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(subtitle, fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        tracks?.let {
                            Text("${it.size} 首", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { tracks?.let { if (it.isNotEmpty()) vm.engine.play(it, 0) } },
                        enabled = !tracks.isNullOrEmpty(),
                    ) { Text("▶ 播放整张") }
                    OutlinedButton(
                        onClick = {
                            val list = tracks ?: return@OutlinedButton
                            scope.launch {
                                var okCount = 0
                                list.forEachIndexed { i, t ->
                                    downloadAllText = "下载中 ${i + 1}/${list.size}「${t.title}」"
                                    if (runCatching { vm.engine.downloadOnly(t) }.getOrDefault(false)) okCount++
                                    vm.libraryTick++
                                }
                                downloadAllText = null
                                vm.refreshLocal(quiet = true)
                                vm.message = "整张下载完成，成功 $okCount/${list.size} 首"
                            }
                        },
                        enabled = !tracks.isNullOrEmpty() && downloadAllText == null,
                    ) { Text("⬇ 下载整张") }
                }
                downloadAllText?.let {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = Orange)
                        Spacer(Modifier.width(8.dp))
                        Text(it, fontSize = 13.sp, color = Orange)
                    }
                }
                HintText("点曲目直接播，边听边按设置里的模式存；下载整张全部下进音乐库。FLAC 最高音质，拿不到自动换源。")
            }
            when {
                failed -> item {
                    EmptyCard("加载失败", "检查网络后重试。", "重试") { reloadTick++ }
                }
                tracks == null -> item {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
                        Spacer(Modifier.width(10.dp))
                        Text("正在加载曲目…")
                    }
                }
                tracks!!.isEmpty() -> item { HintText("这里没有曲目。") }
                else -> itemsIndexed(tracks!!, key = { i, t -> "detail-$loadKey-$i-${t.id}" }) { i, t ->
                    TrackRow(vm, t, tracks!!, i, numberLabel = "%02d".format(i + 1))
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun CloudArtistDetail(vm: AppVm, artist: ArtistItem) {
    var albums by remember(artist.id) { mutableStateOf<List<AlbumItem>?>(null) }
    var failed by remember(artist.id) { mutableStateOf(false) }
    var reloadTick by remember(artist.id) { mutableIntStateOf(0) }
    LaunchedEffect(artist.id, reloadTick) {
        albums = null; failed = false
        val r = runCatching {
            if (artist.source == Source.SUBSONIC) Subsonic.artistAlbums(artist.id)
            else Qobuz.artistAlbums(artist.id)
        }.getOrNull()
        if (r == null) failed = true else albums = r
    }
    Column(Modifier.fillMaxSize()) {
        PageHeader(artist.name) { vm.detail = null }
        LazyColumn {
            item {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(72.dp).clip(CircleShape)) {
                        CoverImageUrl(artist.coverUrl, artist.name, Modifier.fillMaxSize(), cornerDp = 36)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(artist.name, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        Text(artist.source.label, fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                SectionHeader("${artist.name} 的专辑")
            }
            when {
                failed -> item { EmptyCard("加载失败", "检查网络后重试。", "重试") { reloadTick++ } }
                albums == null -> item {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
                        Spacer(Modifier.width(10.dp))
                        Text("正在加载专辑…")
                    }
                }
                albums!!.isEmpty() -> item { HintText("这位歌手在这里没有专辑。") }
                else -> items(albums!!, key = { "artist-album-${it.id}" }) { a ->
                    CloudRow(a.coverUrl, a.title,
                        listOf(a.artist, a.year).filter { it.isNotBlank() }.joinToString(" · ")) {
                        vm.detail = Detail.CloudAlbum(a)
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

// ---------------------------------------------------------------------- 私人服务器曲库

@Composable
private fun SubsonicLibraryScreen(vm: AppVm) {
    var segment by remember { mutableIntStateOf(0) } // 0最新 1随机 2专辑 3歌手
    var albums by remember { mutableStateOf<List<AlbumItem>?>(null) }
    var artists by remember { mutableStateOf<List<ArtistItem>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(segment, reloadTick) {
        failed = false
        if (segment == 3) {
            artists = null
            val r = runCatching { Subsonic.artists() }.getOrNull()
            if (r == null) failed = true else artists = r
        } else {
            albums = null
            val type = when (segment) {
                0 -> "newest"; 1 -> "random"; else -> "alphabeticalByName"
            }
            val r = runCatching { Subsonic.albums(type) }.getOrNull()
            if (r == null) failed = true else albums = r
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader("私人服务器") { vm.detail = null }
        if (Subsonic.serverInfo.isNotBlank()) {
            HintText(Subsonic.serverInfo)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("最新", "随机", "专辑", "歌手").forEachIndexed { i, label ->
                SegmentChip(label, segment == i) { segment = i }
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                failed -> item { EmptyCard("加载失败", "服务器连不上，检查地址和网络。", "重试") { reloadTick++ } }
                segment == 3 -> {
                    if (artists == null) item { LoadingRow("正在加载歌手…") }
                    else if (artists!!.isEmpty()) item { HintText("服务器里没有歌手。") }
                    else items(artists!!, key = { "sub-artist-${it.id}" }) { a ->
                        CloudRow(a.coverUrl, a.name,
                            if (a.albumCount > 0) "${a.albumCount} 张专辑" else "歌手", circle = true) {
                            vm.detail = Detail.CloudArtist(a)
                        }
                    }
                }
                else -> {
                    if (albums == null) item { LoadingRow("正在加载专辑…") }
                    else if (albums!!.isEmpty()) item { HintText("服务器里没有专辑。") }
                    else items(albums!!, key = { "sub-album-${it.id}" }) { a ->
                        CloudRow(a.coverUrl, a.title,
                            listOf(a.artist, a.year).filter { it.isNotBlank() }.joinToString(" · ")) {
                            vm.detail = Detail.CloudAlbum(a)
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun LoadingRow(text: String) {
    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Orange)
        Spacer(Modifier.width(10.dp))
        Text(text)
    }
}

// ---------------------------------------------------------------------- 播放页

private enum class NowPanel { NONE, LYRICS, EQ, QUEUE }

@Composable
private fun NowPlayingScreen(vm: AppVm) {
    val engine = vm.engine
    val current by engine.current.collectAsState()
    val playing by engine.isPlaying.collectAsState()
    val position by engine.positionMs.collectAsState()
    val duration by engine.durationMs.collectAsState()
    val queue by engine.queue.collectAsState()
    val queueIndex by engine.queueIndex.collectAsState()
    val playMode by engine.playMode.collectAsState()
    val status by engine.statusText.collectAsState()
    val cacheProgress by engine.cacheProgress.collectAsState()
    var panel by remember { mutableStateOf(NowPanel.NONE) }
    var dragFraction by remember { mutableStateOf<Float?>(null) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { vm.showNowPlaying = false }) {
                    Text("⌄", fontSize = 28.sp)
                }
                Spacer(Modifier.weight(1f))
                if (queue.isNotEmpty()) {
                    Text("${queueIndex + 1} / ${queue.size}", fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = {
                    panel = if (panel == NowPanel.QUEUE) NowPanel.NONE else NowPanel.QUEUE
                }) { Text("☰", fontSize = 20.sp) }
            }

            val track = current
            if (track == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("没有正在播放的歌曲", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@Column
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (panel) {
                    NowPanel.NONE -> Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CoverImage(
                            track,
                            Modifier.fillMaxWidth(0.92f).aspectRatio(1f)
                                .shadow(16.dp, RoundedCornerShape(18.dp)),
                            cornerDp = 18, refreshTick = vm.libraryTick,
                        )
                        Spacer(Modifier.height(22.dp))
                        Text(track.displayTitle, fontSize = 21.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(4.dp))
                        Text(track.displayArtist, fontSize = 15.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (track.quality.isNotBlank()) SmallChip(track.quality, Orange)
                            SmallChip(track.source.label)
                            Text(track.displayAlbum, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    NowPanel.LYRICS -> LyricsPanel(vm, track, position)
                    NowPanel.EQ -> EqPanel(vm)
                    NowPanel.QUEUE -> QueuePanel(vm)
                }
            }

            if (status.isNotBlank()) {
                Text(status, fontSize = 12.sp, color = Orange, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp))
            }

            // 精致进度条：细圆角 + 橙色已播 + 浅橙缓存段 + 圆拖柄
            val playedFrac = dragFraction
                ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            ProgressBar(
                fraction = playedFrac,
                cacheFraction = cacheProgress,
                onDrag = { dragFraction = it },
                onSeek = { f ->
                    dragFraction = null
                    if (duration > 0) engine.seekTo((f * duration).toLong())
                },
            )
            Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                val shownPos = if (dragFraction != null && duration > 0)
                    (dragFraction!! * duration).toLong() else position
                Text(formatTime((shownPos / 1000).toInt()), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                val remain = ((duration - shownPos).coerceAtLeast(0) / 1000).toInt()
                Text("-${formatTime(remain)}", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 五键：随机 / 上一首 / 播放 / 下一首 / 单曲循环
            Row(
                Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ModeButton("⇌", "随机", playMode == PlayMode.SHUFFLE) {
                    engine.setPlayMode(
                        if (playMode == PlayMode.SHUFFLE) PlayMode.SEQUENTIAL else PlayMode.SHUFFLE)
                }
                IconButton(onClick = { engine.previous() }, modifier = Modifier.size(52.dp)) {
                    Text("⏮", fontSize = 26.sp)
                }
                Box(
                    Modifier.size(68.dp).clip(CircleShape).background(Orange)
                        .clickable { engine.toggle() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (playing) "❚❚" else "▶", color = Color.White, fontSize = 26.sp)
                }
                IconButton(onClick = { engine.next() }, modifier = Modifier.size(52.dp)) {
                    Text("⏭", fontSize = 26.sp)
                }
                ModeButton("↻¹", "单曲", playMode == PlayMode.REPEAT_ONE) {
                    engine.setPlayMode(
                        if (playMode == PlayMode.REPEAT_ONE) PlayMode.SEQUENTIAL else PlayMode.REPEAT_ONE)
                }
            }
            Text(
                "播放模式：" + when (playMode) {
                    PlayMode.SEQUENTIAL -> "顺序"
                    PlayMode.SHUFFLE -> "随机"
                    PlayMode.REPEAT_ONE -> "单曲循环"
                },
                fontSize = 12.sp, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                PanelButton("歌词", panel == NowPanel.LYRICS) {
                    panel = if (panel == NowPanel.LYRICS) NowPanel.NONE else NowPanel.LYRICS
                }
                PanelButton("均衡器", panel == NowPanel.EQ) {
                    panel = if (panel == NowPanel.EQ) NowPanel.NONE else NowPanel.EQ
                }
                PanelButton("队列", panel == NowPanel.QUEUE) {
                    panel = if (panel == NowPanel.QUEUE) NowPanel.NONE else NowPanel.QUEUE
                }
            }
        }
    }
}

@Composable
private fun ModeButton(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(52.dp).clip(RoundedCornerShape(10.dp)).clickable { onClick() }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(icon, fontSize = 20.sp,
            color = if (active) Orange else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
        Text(label, fontSize = 11.sp,
            color = if (active) Orange else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PanelButton(label: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (active) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50),
        modifier = Modifier.clickable { onClick() },
    ) {
        Text(label, fontSize = 13.sp,
            color = if (active) Orange else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
    }
}

@Composable
private fun ProgressBar(
    fraction: Float,
    cacheFraction: Float,
    onDrag: (Float) -> Unit,
    onSeek: (Float) -> Unit,
) {
    var lastDrag by remember { mutableStateOf(fraction) }
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(28.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onSeek((offset.x / size.width).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        lastDrag = (offset.x / size.width).coerceIn(0f, 1f)
                        onDrag(lastDrag)
                    },
                    onDragEnd = { onSeek(lastDrag) },
                    onDragCancel = { onSeek(lastDrag) },
                ) { change, _ ->
                    change.consume()
                    lastDrag = (change.position.x / size.width).coerceIn(0f, 1f)
                    onDrag(lastDrag)
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val width = maxWidth
        val density = LocalDensity.current
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant))
        if (cacheFraction > 0f) {
            Box(Modifier.width(width * cacheFraction.coerceIn(0f, 1f)).height(4.dp)
                .clip(RoundedCornerShape(2.dp)).background(OrangeSoft))
        }
        Box(Modifier.width(width * fraction.coerceIn(0f, 1f)).height(4.dp)
            .clip(RoundedCornerShape(2.dp)).background(Orange))
        val thumbOffset = with(density) { (width * fraction.coerceIn(0f, 1f)).toPx() }
        Box(
            Modifier.offset(x = with(density) { (thumbOffset - 7.dp.toPx()).toDp() })
                .size(14.dp).clip(CircleShape).background(Color.White)
                .shadow(2.dp, CircleShape),
        )
    }
}

@Composable
private fun LyricsPanel(vm: AppVm, track: Track, positionMs: Long) {
    var lines by remember(track.id) { mutableStateOf<List<LrcLine>?>(null) }
    var plainText by remember(track.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(track.id) {
        lines = null; plainText = null
        val text = withContext(Dispatchers.IO) {
            runCatching { Matcher.readLyrics(track) }.getOrNull()
        } ?: runCatching {
            when (track.source) {
                Source.QOBUZ -> Qobuz.lyrics(track)
                Source.SUBSONIC -> Subsonic.lyrics(track)
                Source.LOCAL -> null
            }
        }.getOrNull()
        if (text.isNullOrBlank()) {
            lines = emptyList()
        } else {
            val parsed = parseLrc(text)
            if (parsed.isEmpty()) { plainText = text; lines = emptyList() }
            else lines = parsed
        }
    }
    when {
        lines == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Orange)
        }
        plainText != null -> LazyColumn(Modifier.fillMaxSize()) {
            item {
                Text(plainText!!, fontSize = 15.sp, lineHeight = 24.sp,
                    modifier = Modifier.padding(8.dp))
            }
        }
        lines!!.isEmpty() -> Column(
            Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("没有歌词", fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text("把同名 .lrc 文件和歌曲一起导入即可显示，或点首页 ✦ 补全。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
        }
        else -> {
            val list = lines!!
            val currentIdx = remember(positionMs, list) {
                var idx = -1
                for (i in list.indices) {
                    if (list[i].timeMs <= positionMs) idx = i else break
                }
                idx
            }
            val state = rememberLazyListState()
            LaunchedEffect(currentIdx) {
                if (currentIdx >= 0) {
                    runCatching { state.animateScrollToItem(maxOf(0, currentIdx - 3)) }
                }
            }
            LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
                itemsIndexed(list, key = { i, l -> "lrc-$i-${l.timeMs}" }) { i, line ->
                    val active = i == currentIdx
                    Text(
                        if (line.text.isBlank()) "♪" else line.text,
                        fontSize = if (active) 18.sp else 15.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                        color = if (active) Orange
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                            .clickable { vm.engine.seekTo(line.timeMs) }
                            .padding(vertical = 7.dp, horizontal = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun EqPanel(vm: AppVm) {
    val freqLabels = listOf("60", "230", "910", "3.6k", "14k")
    val presets = listOf(
        "平直" to listOf(0, 0, 0, 0, 0),
        "流行" to listOf(3, 1, -1, 2, 4),
        "摇滚" to listOf(5, 3, -1, 3, 5),
        "古典" to listOf(4, 2, 0, 2, 4),
        "低音增强" to listOf(7, 5, 1, 0, 0),
        "人声" to listOf(-2, 0, 4, 4, 1),
    )
    val gains = remember {
        mutableStateListOf<Int>().apply {
            for (b in 0 until 5) add(vm.engine.eqBandLevel(b) / 100)
        }
    }
    fun applyPreset(values: List<Int>) {
        for (b in 0 until 5) {
            gains[b] = values[b]
            vm.engine.setEqBand(b, (values[b] * 100).toShort())
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 4.dp)) {
        Text("均衡器", fontWeight = FontWeight.Bold, fontSize = 17.sp,
            modifier = Modifier.padding(vertical = 10.dp))
        for (band in 0 until 5) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()) {
                Text(freqLabels[band], fontSize = 12.sp, modifier = Modifier.width(38.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(
                    value = gains[band].toFloat(),
                    onValueChange = { v ->
                        gains[band] = v.toInt()
                        vm.engine.setEqBand(band, (v.toInt() * 100).toShort())
                    },
                    valueRange = -12f..12f,
                    steps = 23,
                    modifier = Modifier.weight(1f),
                )
                Text("%+d".format(gains[band]), fontSize = 12.sp,
                    modifier = Modifier.width(34.dp), textAlign = TextAlign.End,
                    color = if (gains[band] == 0) MaterialTheme.colorScheme.onSurfaceVariant else Orange)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            for ((name, values) in presets) {
                val active = gains.toList() == values
                Surface(
                    color = if (active) Orange else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.clickable { applyPreset(values) },
                ) {
                    Text(name, fontSize = 12.sp,
                        color = if (active) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("系统均衡器，本地和流播都生效；增益会自动记住。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun QueuePanel(vm: AppVm) {
    val queue by vm.engine.queue.collectAsState()
    val queueIndex by vm.engine.queueIndex.collectAsState()
    val playMode by vm.engine.playMode.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = 8.dp)) {
            Text("播放队列", fontWeight = FontWeight.Bold, fontSize = 17.sp,
                modifier = Modifier.weight(1f))
            listOf(PlayMode.SEQUENTIAL to "顺序", PlayMode.SHUFFLE to "随机",
                PlayMode.REPEAT_ONE to "单曲").forEach { (mode, label) ->
                SegmentChip(label, playMode == mode) { vm.engine.setPlayMode(mode) }
                Spacer(Modifier.width(6.dp))
            }
        }
        if (queue.isEmpty()) {
            HintText("队列是空的。")
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                itemsIndexed(queue, key = { i, t -> "queue-$i-${t.id}" }) { i, t ->
                    val isCurrent = i == queueIndex
                    Row(
                        Modifier.fillMaxWidth()
                            .background(
                                if (isCurrent) MaterialTheme.colorScheme.primaryContainer
                                else Color.Transparent)
                            .clickable { vm.engine.play(queue, i) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${i + 1}", fontSize = 12.sp, modifier = Modifier.width(26.dp),
                            color = if (isCurrent) Orange
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                        CoverImage(t, Modifier.size(40.dp), refreshTick = vm.libraryTick)
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                color = if (isCurrent) Orange
                                else MaterialTheme.colorScheme.onSurface)
                            Text("${t.displayArtist} · ${t.source.label}", maxLines = 1,
                                overflow = TextOverflow.Ellipsis, fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { if (i > 0) vm.engine.moveQueue(i, i - 1) },
                            modifier = Modifier.size(34.dp)) { Text("↑", fontSize = 15.sp) }
                        IconButton(onClick = { if (i < queue.lastIndex) vm.engine.moveQueue(i, i + 1) },
                            modifier = Modifier.size(34.dp)) { Text("↓", fontSize = 15.sp) }
                        IconButton(onClick = { vm.engine.removeFromQueue(i) },
                            modifier = Modifier.size(34.dp)) {
                            Text("✕", fontSize = 14.sp, color = Color(0xFFDC2626))
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- 设置页

@Composable
private fun SettingsScreen(vm: AppVm) {
    val scope = rememberCoroutineScope()
    val streamMode by vm.engine.streamMode.collectAsState()
    val playMode by vm.engine.playMode.collectAsState()
    val sourcePriority by vm.engine.sourcePriority.collectAsState()
    var cacheBytes by remember { mutableStateOf(0L) }
    var cacheTick by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    var subUrl by remember { mutableStateOf(Subsonic.baseUrl) }
    var subUser by remember { mutableStateOf(Subsonic.username) }
    var subPass by remember { mutableStateOf("") }
    var subTesting by remember { mutableStateOf(false) }

    LaunchedEffect(cacheTick) {
        cacheBytes = withContext(Dispatchers.IO) {
            runCatching { Library.cacheSize(vm.context) }.getOrDefault(0L)
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader("设置") { vm.showSettings = false }
        LazyColumn(Modifier.fillMaxSize()) {
            item { SectionHeader("音源优先级", "在线音源只有私人服务器和 Qobuz。搜索分区、榜单点歌、播不了换源都按这个顺序排，本地始终第一。") }
            item {
                SettingsCard {
                    StreamModeRow("私人服务器优先",
                        "先找你自己服务器里的歌，没有再去 Qobuz 匹配无损版。",
                        sourcePriority == SourcePriority.SUBSONIC_FIRST) {
                        vm.engine.setSourcePriority(SourcePriority.SUBSONIC_FIRST)
                    }
                    HorizontalDivider()
                    StreamModeRow("Qobuz 优先",
                        "先去 Qobuz 匹配无损版，没有再回私人服务器找。",
                        sourcePriority == SourcePriority.QOBUZ_FIRST) {
                        vm.engine.setSourcePriority(SourcePriority.QOBUZ_FIRST)
                    }
                }
            }

            item { SectionHeader("边听模式", "点播在线歌曲时怎么存。切换后对之后点播的歌生效；手动点下载的歌始终下载进音乐库。") }
            item {
                SettingsCard {
                    StreamModeRow("边听边下载",
                        "听的歌直接下载进音乐库，下完就是本地歌曲，标记已下载。占空间，但离线能听。",
                        streamMode == StreamMode.DOWNLOAD) { vm.engine.setStreamMode(StreamMode.DOWNLOAD) }
                    HorizontalDivider()
                    StreamModeRow("边听边缓存",
                        "缓存在缓存文件夹，不进音乐库、不标记已下载；下次播同一首用缓存秒开。可在下面清缓存。",
                        streamMode == StreamMode.CACHE) { vm.engine.setStreamMode(StreamMode.CACHE) }
                    HorizontalDivider()
                    StreamModeRow("纯流媒体",
                        "只流播不存任何文件，最省空间。每次听都要联网，拖进度靠流缓冲。",
                        streamMode == StreamMode.STREAM_ONLY) { vm.engine.setStreamMode(StreamMode.STREAM_ONLY) }
                }
            }

            item { SectionHeader("播放模式") }
            item {
                SettingsCard {
                    listOf(PlayMode.SEQUENTIAL to "顺序", PlayMode.SHUFFLE to "随机",
                        PlayMode.REPEAT_ONE to "单曲循环").forEachIndexed { i, (mode, label) ->
                        if (i > 0) HorizontalDivider()
                        Row(
                            Modifier.fillMaxWidth().clickable { vm.engine.setPlayMode(mode) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, Modifier.weight(1f), fontSize = 15.sp)
                            RadioButton(selected = playMode == mode,
                                onClick = { vm.engine.setPlayMode(mode) })
                        }
                    }
                }
            }

            item { SectionHeader("私人服务器", "连你自己笔记本改的服务器，听存那儿的歌，原始音质不转码。配置后首页搜索会多一个「私人服务器」分区。") }
            item {
                SettingsCard {
                    Column(Modifier.padding(16.dp)) {
                        if (vm.subsonicConfigured) {
                            Text("已连接", fontWeight = FontWeight.Bold, color = Orange)
                            if (Subsonic.serverInfo.isNotBlank()) {
                                Text(Subsonic.serverInfo, fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(onClick = {
                                    vm.showSettings = false
                                    vm.detail = Detail.SubsonicLibrary
                                }) { Text("浏览服务器曲库") }
                                OutlinedButton(onClick = {
                                    Subsonic.clear()
                                    vm.subsonicConfigured = false
                                    vm.message = "已断开私人服务器"
                                }) { Text("断开") }
                            }
                            Spacer(Modifier.height(14.dp))
                            HorizontalDivider()
                            Spacer(Modifier.height(14.dp))
                        }
                        OutlinedTextField(subUrl, { subUrl = it }, Modifier.fillMaxWidth(),
                            label = { Text("服务器地址，如 http://192.168.1.10:4533") },
                            singleLine = true)
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(subUser, { subUser = it }, Modifier.fillMaxWidth(),
                            label = { Text("账号") }, singleLine = true)
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(subPass, { subPass = it }, Modifier.fillMaxWidth(),
                            label = { Text("密码") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation())
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                subTesting = true
                                scope.launch {
                                    val r = Subsonic.testAndSave(subUrl.trim(), subUser.trim(), subPass)
                                    subTesting = false
                                    r.onSuccess {
                                        vm.subsonicConfigured = true
                                        vm.message = "私人服务器连接成功"
                                    }.onFailure {
                                        vm.message = "连接失败：${it.message ?: "检查地址账号密码"}"
                                    }
                                }
                            },
                            enabled = !subTesting && subUrl.isNotBlank() && subUser.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (subTesting) "测试中…" else "测试连接并保存") }
                    }
                }
            }

            item { SectionHeader("缓存") }
            item {
                SettingsCard {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("缓存占用", fontSize = 15.sp)
                            Text(formatBytes(cacheBytes), fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = { confirmClear = true }) {
                            Text("清除缓存", color = Color(0xFFDC2626))
                        }
                    }
                }
            }

            item { SectionHeader("账号与补全") }
            item {
                SettingsCard {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Qobuz", fontSize = 15.sp)
                            Text(
                                when {
                                    Qobuz.builtIn && vm.qobuzLoggedIn -> "已内置登录"
                                    vm.qobuzLoggedIn -> "已登录"
                                    else -> "未登录"
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (vm.qobuzLoggedIn) {
                            TextButton(onClick = {
                                Qobuz.logout(); vm.qobuzLoggedIn = false
                            }) { Text("退出") }
                        } else {
                            TextButton(onClick = {
                                vm.showSettings = false; vm.tab = 3
                            }) { Text("去登录") }
                        }
                    }
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth().clickable { vm.enrichAll() }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("✦ 补全全部封面歌词", Modifier.weight(1f), fontSize = 15.sp)
                        if (vm.enriching) {
                            CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp, color = Orange)
                        }
                    }
                }
            }

            item {
                HintText("无损播放器 · 本地 FLAC 24/192 直播，在线音源私人服务器与 Qobuz 按优先级自动换源。")
                Spacer(Modifier.height(28.dp))
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除缓存？") },
            text = { Text("只清边听边缓存的文件，音乐库里下载的歌不删。缓存的歌下次播放会重新流播/缓存。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { Library.clearCache(vm.context) }
                        }
                        cacheTick++
                        vm.message = "缓存已清除"
                    }
                }) { Text("清除", color = Color(0xFFDC2626)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column { content() }
    }
}

@Composable
private fun StreamModeRow(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            Text(detail, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        RadioButton(selected = selected, onClick = onClick)
    }
}
