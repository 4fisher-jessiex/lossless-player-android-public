package com.losslessplayer.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 发现板块(移植 iOS DiscoverView.swift):只留四个音源的官方推荐——
 * 中文板块在前(私人华语专辑、Qobuz/Tidal/Deezer 华语歌单),
 * 后面是四家官方推荐(私人最新/随机、Qobuz 新专辑/热门/编辑精选、
 * Tidal 官方歌单、Deezer 热门单曲/歌单)。不再有 QQ 榜单。
 * 点歌/点专辑/点歌单走各自原音源。
 *
 * Qobuz/私人服务器没有现成的华语/歌手接口,这里用现有 API 派生:
 * Qobuz 华语歌单 = 华语关键词搜歌单筛中文标题;私人华语专辑 =
 * 专辑列表筛中文标题/歌手。Tidal/Deezer 走服务契约方法。
 * 板块并发加载,哪个先回来哪个先回调;失败/为空不回调,
 * 调用方保留旧内容(刷新失败板块不消失)。
 */
data class DiscoverBlock(
    val key: String,
    val title: String,
    val subtitle: String,
    val albums: List<AlbumItem> = emptyList(),
    val playlists: List<PlaylistItem> = emptyList(),
    val tracks: List<Track> = emptyList(),
) {
    val isEmpty: Boolean
        get() = albums.isEmpty() && playlists.isEmpty() && tracks.isEmpty()
}

/** 专辑栏/歌手栏的一个来源板块 */
data class ArtistBlock(
    val key: String,
    val title: String,
    val subtitle: String,
    val artists: List<ArtistItem> = emptyList(),
)

object Discover {

    /** 板块顺序:中文在前,官方推荐在后。UI 按这个顺序排,后到的不乱序。 */
    val sectionOrder: List<String> = listOf(
        "cn-private", "cn-qobuz", "cn-tidal", "cn-deezer",
        "private-newest", "private-random",
        "qobuz-new", "qobuz-hot", "qobuz-editor",
        "tidal-featured", "deezer-chart", "deezer-playlists",
    )

    private val loaders: Map<String, suspend () -> DiscoverBlock> = mapOf(
        "cn-private" to {
            DiscoverBlock("cn-private", "华语专辑", "私人服务器 · 中文推荐",
                albums = privateChineseAlbums())
        },
        "cn-qobuz" to {
            DiscoverBlock("cn-qobuz", "华语歌单", "Qobuz · 中文推荐",
                playlists = qobuzChinesePlaylists())
        },
        "cn-tidal" to {
            DiscoverBlock("cn-tidal", "华语歌单", "Tidal · 中文推荐",
                playlists = if (tidalConfigured()) {
                    runCatching { TidalService.chinesePlaylists() }.getOrDefault(emptyList())
                } else emptyList())
        },
        "cn-deezer" to {
            DiscoverBlock("cn-deezer", "华语歌单", "Deezer · 中文推荐",
                playlists = runCatching { DeezerService.chinesePlaylists() }
                    .getOrDefault(emptyList()))
        },
        "private-newest" to {
            DiscoverBlock("private-newest", "最新入库", "私人服务器",
                albums = privateAlbums("newest"))
        },
        "private-random" to {
            DiscoverBlock("private-random", "随机专辑", "私人服务器",
                albums = privateAlbums("random"))
        },
        "qobuz-new" to {
            DiscoverBlock("qobuz-new", "新专辑", "Qobuz 官方推荐",
                albums = if (Qobuz.isLoggedIn) {
                    runCatching { Qobuz.featuredNewAlbums() }.getOrDefault(emptyList())
                } else emptyList())
        },
        "qobuz-hot" to {
            DiscoverBlock("qobuz-hot", "热门专辑", "Qobuz 大家都在听",
                albums = if (Qobuz.isLoggedIn) {
                    runCatching { Qobuz.featuredHotAlbums() }.getOrDefault(emptyList())
                } else emptyList())
        },
        "qobuz-editor" to {
            DiscoverBlock("qobuz-editor", "编辑精选歌单", "Qobuz 官方推荐",
                playlists = if (Qobuz.isLoggedIn) {
                    runCatching { Qobuz.featuredPlaylists() }.getOrDefault(emptyList())
                } else emptyList())
        },
        "tidal-featured" to {
            DiscoverBlock("tidal-featured", "官方歌单", "Tidal 官方推荐",
                playlists = if (tidalConfigured()) {
                    runCatching { TidalService.featuredPlaylists() }.getOrDefault(emptyList())
                } else emptyList())
        },
        "deezer-chart" to {
            DiscoverBlock("deezer-chart", "热门单曲", "Deezer 官方榜单",
                tracks = runCatching { DeezerService.chartTracks() }.getOrDefault(emptyList()))
        },
        "deezer-playlists" to {
            DiscoverBlock("deezer-playlists", "热门歌单", "Deezer 官方榜单",
                playlists = runCatching { DeezerService.chartPlaylists() }
                    .getOrDefault(emptyList()))
        },
    )

    /** 并发加载全部板块,逐个回调(在调用方调度器上,UI 可直接改状态) */
    suspend fun loadAll(onBlock: (DiscoverBlock) -> Unit) = coroutineScope {
        for (key in sectionOrder) {
            launch {
                val block = loadSection(key) ?: return@launch
                runCatching { onBlock(block) }
            }
        }
    }

    /** 单个板块加载/刷新;为空或失败返回 null,调用方保留旧内容 */
    suspend fun loadSection(key: String): DiscoverBlock? {
        val loader = loaders[key] ?: return null
        val block = withContext(Dispatchers.IO) {
            runCatching { loader() }.getOrNull()
        } ?: return null
        return block.takeIf { !it.isEmpty }
    }

    /** 兼容旧调用:映射成 Models 的 DiscoverSection */
    suspend fun load(onSection: (DiscoverSection) -> Unit) {
        loadAll { block ->
            onSection(
                DiscoverSection(block.title, block.subtitle,
                    block.albums, block.playlists, block.tracks)
            )
        }
    }

    // MARK: 专辑栏(本地之外:私人推荐/Qobuz 新热门/Tidal 推荐/Deezer 热门)

    suspend fun loadAlbumBrowse(onBlock: (DiscoverBlock) -> Unit) = coroutineScope {
        val jobs: List<suspend () -> DiscoverBlock> = listOf(
            {
                DiscoverBlock("albums-private", "推荐专辑", "私人服务器 · 最新/随机",
                    albums = (privateAlbums("newest") + privateAlbums("random"))
                        .distinctBy { it.id }.take(24))
            },
            {
                DiscoverBlock("albums-qobuz-new", "新专辑", "Qobuz 官方推荐",
                    albums = if (Qobuz.isLoggedIn) {
                        runCatching { Qobuz.featuredNewAlbums() }.getOrDefault(emptyList())
                    } else emptyList())
            },
            {
                DiscoverBlock("albums-qobuz-hot", "热门专辑", "Qobuz 大家都在听",
                    albums = if (Qobuz.isLoggedIn) {
                        runCatching { Qobuz.featuredHotAlbums() }.getOrDefault(emptyList())
                    } else emptyList())
            },
            {
                DiscoverBlock("albums-tidal", "推荐专辑", "Tidal 官方推荐",
                    albums = if (tidalConfigured()) {
                        runCatching { TidalService.recommendedAlbums() }
                            .getOrDefault(emptyList())
                    } else emptyList())
            },
            {
                DiscoverBlock("albums-deezer", "热门专辑", "Deezer 官方榜单",
                    albums = runCatching { DeezerService.hotAlbums() }
                        .getOrDefault(emptyList()))
            },
        )
        for (job in jobs) {
            launch {
                val block = withContext(Dispatchers.IO) {
                    runCatching { job() }.getOrNull()
                } ?: return@launch
                if (!block.isEmpty) runCatching { onBlock(block) }
            }
        }
    }

    // MARK: 歌手栏(本地之外:私人/Qobuz 热门/Tidal 热门/Deezer 热门)

    suspend fun loadArtistBrowse(onBlock: (ArtistBlock) -> Unit) = coroutineScope {
        val jobs: List<suspend () -> ArtistBlock> = listOf(
            {
                ArtistBlock("artists-private", "歌手", "私人服务器",
                    artists = privateHotArtists())
            },
            {
                ArtistBlock("artists-qobuz", "热门歌手", "Qobuz",
                    artists = qobuzHotArtists())
            },
            {
                ArtistBlock("artists-tidal", "热门歌手", "Tidal",
                    artists = if (tidalConfigured()) {
                        runCatching { TidalService.hotArtists() }.getOrDefault(emptyList())
                    } else emptyList())
            },
            {
                ArtistBlock("artists-deezer", "热门歌手", "Deezer 官方榜单",
                    artists = runCatching { DeezerService.hotArtists() }
                        .getOrDefault(emptyList()))
            },
        )
        for (job in jobs) {
            launch {
                val block = withContext(Dispatchers.IO) {
                    runCatching { job() }.getOrNull()
                } ?: return@launch
                if (block.artists.isNotEmpty()) runCatching { onBlock(block) }
            }
        }
    }

    // MARK: 现有 API 派生(Qobuz/私人没有专用接口的部分)

    private fun tidalConfigured(): Boolean =
        runCatching { TidalService.isConfigured }.getOrDefault(false)

    private suspend fun privateAlbums(type: String): List<AlbumItem> {
        if (!Subsonic.isConfigured) return emptyList()
        return runCatching { Subsonic.albums(type) }.getOrDefault(emptyList()).take(24)
    }

    /** 私人华语专辑:全专辑里筛中文标题/歌手;筛不到再按华语关键词搜歌派生专辑 */
    private suspend fun privateChineseAlbums(): List<AlbumItem> {
        if (!Subsonic.isConfigured) return emptyList()
        val all = runCatching { Subsonic.albums("alphabeticalByName") }
            .getOrDefault(emptyList())
        val chinese = all.filter { hasCjk(it.title) || hasCjk(it.artist) }
        if (chinese.isNotEmpty()) return chinese.take(24)
        val tracks = runCatching { Subsonic.search("华语") }.getOrDefault(emptyList())
        return tracks.filter { it.albumId.orEmpty().isNotBlank() }
            .distinctBy { it.albumId }
            .map {
                AlbumItem(it.albumId.orEmpty(), it.displayAlbum, it.displayArtist,
                    it.coverUrl, Source.SUBSONIC)
            }.take(24)
    }

    /** Qobuz 华语歌单:华语关键词搜歌单,筛中文/华语标题,去重 */
    private suspend fun qobuzChinesePlaylists(): List<PlaylistItem> {
        if (!Qobuz.isLoggedIn) return emptyList()
        val found = mutableListOf<PlaylistItem>()
        for (keyword in listOf("华语流行", "国语", "中文歌单", "Mandopop")) {
            val playlists = runCatching { Qobuz.searchAll(keyword).playlists }
                .getOrDefault(emptyList())
            found += playlists.filter { isChinesePlaylistTitle(it.title) }
            if (found.distinctBy { it.id }.size >= 12) break
        }
        return found.distinctBy { it.id }.take(24)
    }

    /** 私人歌手:按专辑数排,多的在前 */
    private suspend fun privateHotArtists(): List<ArtistItem> {
        if (!Subsonic.isConfigured) return emptyList()
        return runCatching { Subsonic.artists() }.getOrDefault(emptyList())
            .sortedByDescending { it.albumCount }.take(30)
    }

    /** Qobuz 热门歌手:热门+新专辑的歌手去重(无歌手 id 时用名字,歌手页按名查) */
    private suspend fun qobuzHotArtists(): List<ArtistItem> {
        if (!Qobuz.isLoggedIn) return emptyList()
        val albums = runCatching { Qobuz.featuredHotAlbums() }.getOrDefault(emptyList()) +
            runCatching { Qobuz.featuredNewAlbums() }.getOrDefault(emptyList())
        return albums.filter { it.artist.isNotBlank() && it.artist != "未知歌手" }
            .distinctBy { NameMatch.norm(it.artist) }
            .map { ArtistItem(it.artist, it.artist, it.coverUrl, Source.QOBUZ) }
            .take(30)
    }

    private fun hasCjk(text: String): Boolean =
        text.any { it in '一'..'鿿' }

    private fun isChinesePlaylistTitle(title: String): Boolean {
        if (hasCjk(title)) return true
        val lower = title.lowercase()
        return listOf("mandopop", "chinese", "taiwan", "hong kong", "cantopop")
            .any { it in lower }
    }
}
