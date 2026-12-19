package com.losslessplayer.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 收藏 + 自建歌单(移植 iOS UserLibrary.swift)。
 * 一份 filesDir/user-library.json 存收藏与歌单;云端歌只存音源与曲目 id
 * (不存临时流地址),点播按原音源重新取流;本地歌存绝对路径。
 * 状态用 Compose mutableStateOf 暴露,UI 直接读即可自动刷新。
 */
data class SavedTrack(
    val id: String,
    val source: Source,
    val sourceId: String = "",
    val title: String,
    val artist: String,
    val album: String = "未知专辑",
    val durationSec: Int = 0,
    val coverUrl: String? = null,
    val localPath: String? = null,
    val quality: String = "",
    val extra: String = "",
    val artistId: String = "",
    val albumId: String = "",
    val preferQobuz: Boolean = false,
    val addedAt: Long = System.currentTimeMillis(),
) {
    fun toTrack(): Track = Track(
        title = title,
        artist = artist,
        album = album,
        durationSec = durationSec,
        source = source,
        sourceId = sourceId,
        extra = extra,
        coverUrl = coverUrl,
        localPath = localPath,
        quality = quality,
        preferQobuz = preferQobuz,
        artistId = artistId,
        albumId = albumId,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("source", source.name); put("sourceId", sourceId)
        put("title", title); put("artist", artist); put("album", album)
        put("durationSec", durationSec); put("coverUrl", coverUrl ?: JSONObject.NULL)
        put("localPath", localPath ?: JSONObject.NULL); put("quality", quality)
        put("extra", extra); put("artistId", artistId); put("albumId", albumId)
        put("preferQobuz", preferQobuz); put("addedAt", addedAt)
    }

    companion object {
        fun fromTrack(track: Track): SavedTrack {
            val cloud = track.source != Source.LOCAL && track.sourceId.isNotBlank()
            val id = when {
                cloud -> "${track.source.name.lowercase()}:${track.sourceId}"
                track.localPath != null -> "local:${track.localPath}"
                else -> "${track.source.name.lowercase()}:${NameMatch.norm(track.title)}|${NameMatch.norm(track.artist)}"
            }
            return SavedTrack(
                id = id,
                source = track.source,
                sourceId = if (cloud) track.sourceId else "",
                title = track.displayTitle,
                artist = track.displayArtist,
                album = track.displayAlbum,
                durationSec = track.durationSec,
                coverUrl = track.coverUrl,
                localPath = if (cloud) null else track.localPath,
                quality = track.quality,
                extra = track.extra,
                artistId = track.artistId.orEmpty(),
                albumId = track.albumId.orEmpty(),
                preferQobuz = track.preferQobuz,
            )
        }

        fun fromJson(o: JSONObject): SavedTrack? {
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            val source = runCatching { Source.valueOf(o.optString("source")) }
                .getOrDefault(Source.LOCAL)
            fun str(key: String): String? =
                if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }
            return SavedTrack(
                id = id,
                source = source,
                sourceId = o.optString("sourceId"),
                title = o.optString("title").ifBlank { "未知歌曲" },
                artist = o.optString("artist").ifBlank { "未知歌手" },
                album = o.optString("album").ifBlank { "未知专辑" },
                durationSec = o.optInt("durationSec"),
                coverUrl = str("coverUrl"),
                localPath = str("localPath"),
                quality = o.optString("quality"),
                extra = o.optString("extra"),
                artistId = o.optString("artistId"),
                albumId = o.optString("albumId"),
                preferQobuz = o.optBoolean("preferQobuz"),
                addedAt = o.optLong("addedAt", System.currentTimeMillis()),
            )
        }
    }
}

data class UserPlaylist(
    val id: String,
    val name: String,
    val tracks: List<SavedTrack> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val coverUrl: String? get() = tracks.firstNotNullOfOrNull { it.coverUrl }
}

object UserLibrary {
    var favorites by mutableStateOf<List<SavedTrack>>(emptyList())
        private set
    var playlists by mutableStateOf<List<UserPlaylist>>(emptyList())
        private set

    private var file: File? = null

    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, "user-library.json")
        file = f
        runCatching {
            if (f.isFile) {
                val root = JSONObject(f.readText(Charsets.UTF_8))
                favorites = root.optJSONArray("favorites").toSavedTracks()
                playlists = root.optJSONArray("playlists").toPlaylists()
            }
        }
        runCatching {
            AppLog.log("收藏歌单", "载入收藏 ${favorites.size} 首、自建歌单 ${playlists.size} 张")
        }
    }

    private fun JSONArray?.toSavedTracks(): List<SavedTrack> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it)?.let(SavedTrack::fromJson) }
            .distinctBy { it.id }
    }

    private fun JSONArray?.toPlaylists(): List<UserPlaylist> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { i ->
            val o = optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            UserPlaylist(
                id = id,
                name = o.optString("name").ifBlank { "未命名歌单" },
                tracks = o.optJSONArray("tracks").toSavedTracks(),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
            )
        }
    }

    @Synchronized
    private fun save() {
        val f = file ?: return
        runCatching {
            val root = JSONObject().apply {
                put("favorites", JSONArray().apply { favorites.forEach { put(it.toJson()) } })
                put("playlists", JSONArray().apply {
                    playlists.forEach { p ->
                        put(JSONObject().apply {
                            put("id", p.id); put("name", p.name)
                            put("createdAt", p.createdAt); put("updatedAt", p.updatedAt)
                            put("tracks", JSONArray().apply { p.tracks.forEach { put(it.toJson()) } })
                        })
                    }
                })
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    // MARK: 收藏

    fun isFavorite(track: Track): Boolean =
        favorites.any { it.id == SavedTrack.fromTrack(track).id }

    /** 返回操作后是否已收藏 */
    fun toggleFavorite(track: Track): Boolean {
        val record = SavedTrack.fromTrack(track)
        return if (favorites.any { it.id == record.id }) {
            favorites = favorites.filterNot { it.id == record.id }
            save()
            runCatching { AppLog.log("收藏歌单", "取消收藏「${record.title}」") }
            false
        } else {
            favorites = listOf(record) + favorites
            save()
            runCatching { AppLog.log("收藏歌单", "收藏「${record.title}」音源=${record.source.label}") }
            true
        }
    }

    fun removeFavorite(id: String) {
        favorites = favorites.filterNot { it.id == id }
        save()
    }

    fun moveFavorite(from: Int, to: Int) {
        if (from !in favorites.indices || to !in favorites.indices || from == to) return
        favorites = favorites.toMutableList().apply { add(to, removeAt(from)) }
        save()
    }

    // MARK: 自建歌单

    fun createPlaylist(name: String, adding: Track? = null): UserPlaylist? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val playlist = UserPlaylist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            tracks = adding?.let { listOf(SavedTrack.fromTrack(it)) } ?: emptyList(),
        )
        playlists = listOf(playlist) + playlists
        save()
        runCatching { AppLog.log("收藏歌单", "新建歌单「$trimmed」") }
        return playlist
    }

    fun renamePlaylist(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        playlists = playlists.map {
            if (it.id == id) it.copy(name = trimmed, updatedAt = System.currentTimeMillis()) else it
        }
        save()
    }

    fun deletePlaylist(id: String) {
        playlists = playlists.filterNot { it.id == id }
        save()
    }

    fun playlist(id: String): UserPlaylist? = playlists.firstOrNull { it.id == id }

    fun contains(playlistId: String, track: Track): Boolean {
        val recordId = SavedTrack.fromTrack(track).id
        return playlist(playlistId)?.tracks?.any { it.id == recordId } == true
    }

    /** 加入/移出二合一,返回操作后是否在歌单里 */
    fun toggleInPlaylist(track: Track, playlistId: String): Boolean {
        val record = SavedTrack.fromTrack(track)
        var inside = false
        playlists = playlists.map { p ->
            if (p.id != playlistId) p else {
                val tracks = if (p.tracks.any { it.id == record.id }) {
                    p.tracks.filterNot { it.id == record.id }
                } else {
                    inside = true
                    p.tracks + record
                }
                p.copy(tracks = tracks, updatedAt = System.currentTimeMillis())
            }
        }
        save()
        if (inside) runCatching {
            AppLog.log("收藏歌单", "「${record.title}」加入歌单「${playlist(playlistId)?.name}」")
        }
        return inside
    }

    fun removeFromPlaylist(playlistId: String, trackId: String) {
        playlists = playlists.map { p ->
            if (p.id == playlistId) p.copy(
                tracks = p.tracks.filterNot { it.id == trackId },
                updatedAt = System.currentTimeMillis(),
            ) else p
        }
        save()
    }

    fun moveInPlaylist(playlistId: String, from: Int, to: Int) {
        playlists = playlists.map { p ->
            if (p.id != playlistId || from !in p.tracks.indices ||
                to !in p.tracks.indices || from == to
            ) p else p.copy(
                tracks = p.tracks.toMutableList().apply { add(to, removeAt(from)) },
                updatedAt = System.currentTimeMillis(),
            )
        }
        save()
    }
}
