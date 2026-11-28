package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMPlaylist
import com.flow.yandexmusic.domain.model.YMTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages user playlists CRUD, track insertion/removal with 409/412 revision conflict retry,
 * and quick-create modal workflow for immediate track addition from anywhere in the app.
 */
@Singleton
class PlaylistsRepository @Inject constructor(
    private val networkClient: YMNetworkClient,
    private val userIdProvider: CurrentUserIdProvider
) : SessionLifecycleListener {

    private val _playlists = MutableStateFlow<List<YMPlaylist>>(emptyList())
    val playlists: StateFlow<List<YMPlaylist>> = _playlists.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _playlistDetailsCache = MutableStateFlow<Map<Int, YMPlaylist>>(emptyMap())
    val playlistDetailsCache: StateFlow<Map<Int, YMPlaylist>> = _playlistDetailsCache.asStateFlow()

    private val _tracksPendingQuickCreate = MutableStateFlow<List<YMTrack>?>(null)
    val tracksPendingQuickCreate: StateFlow<List<YMTrack>?> = _tracksPendingQuickCreate.asStateFlow()

    private val _actionError = MutableStateFlow<String?>(null)
    val actionError: StateFlow<String?> = _actionError.asStateFlow()

    fun beginQuickCreate(tracksToAdd: List<YMTrack>) {
        _tracksPendingQuickCreate.value = tracksToAdd
    }

    fun dismissQuickCreate() {
        _tracksPendingQuickCreate.value = null
    }

    fun clearError() {
        _actionError.value = null
    }

    suspend fun fetchUserPlaylists(forceRefresh: Boolean = true): List<YMPlaylist> {
        val uid = currentUid() ?: return _playlists.value
        _isLoading.value = true
        return try {
            val fetched = networkClient.fetchUserPlaylists(uid = uid, noCache = forceRefresh)
            _playlists.value = fetched
            fetched
        } catch (t: Throwable) {
            _actionError.value = "Не удалось загрузить плейлисты: ${t.message ?: t::class.java.simpleName}"
            _playlists.value
        } finally {
            _isLoading.value = false
        }
    }

    suspend fun fetchPlaylistDetails(uid: String? = null, kind: Int, forceRefresh: Boolean = true): YMPlaylist? {
        val targetUid = uid ?: currentUid() ?: return null
        if (!forceRefresh) {
            _playlistDetailsCache.value[kind]?.takeIf { !it.tracks.isNullOrEmpty() }?.let { return it }
        }
        return try {
            val details = networkClient.fetchPlaylistDetails(targetUid, kind, noCache = forceRefresh)
            updateCachedPlaylist(details)
            details
        } catch (t: Throwable) {
            _actionError.value = "Не удалось загрузить плейлист: ${t.message ?: t::class.java.simpleName}"
            _playlistDetailsCache.value[kind]
        }
    }

    suspend fun createPlaylist(
        title: String,
        description: String? = null,
        visibility: String = "public",
        initialTracks: List<YMTrack> = emptyList()
    ): YMPlaylist? {
        val uid = currentUid() ?: return null
        return try {
            var created = networkClient.createPlaylist(
                uid = uid,
                title = title,
                description = description,
                visibility = visibility
            )
            if (initialTracks.isNotEmpty()) {
                created = addTracks(created, initialTracks) ?: created
            }
            upsertSummary(created)
            updateCachedPlaylist(created)
            _tracksPendingQuickCreate.value = null
            created
        } catch (t: Throwable) {
            _actionError.value = "Не удалось создать плейлист: ${t.message ?: t::class.java.simpleName}"
            null
        }
    }

    suspend fun updatePlaylist(
        kind: Int,
        title: String,
        description: String?,
        visibility: String
    ): YMPlaylist? {
        val uid = currentUid() ?: return null
        return try {
            var updated = networkClient.updatePlaylistName(uid, kind, title)
            if (description != null) {
                updated = networkClient.updatePlaylistDescription(uid, kind, description)
            }
            updated = networkClient.updatePlaylistVisibility(uid, kind, visibility)
            upsertSummary(updated)
            updateCachedPlaylist(updated)
            updated
        } catch (t: Throwable) {
            _actionError.value = "Не удалось обновить плейлист: ${t.message ?: t::class.java.simpleName}"
            null
        }
    }

    suspend fun deletePlaylist(kind: Int): Boolean {
        val uid = currentUid() ?: return false
        return try {
            networkClient.deletePlaylist(uid, kind)
            _playlists.value = _playlists.value.filterNot { it.kind == kind }
            _playlistDetailsCache.value = _playlistDetailsCache.value - kind
            true
        } catch (t: Throwable) {
            _actionError.value = "Не удалось удалить плейлист: ${t.message ?: t::class.java.simpleName}"
            false
        }
    }

    suspend fun addTracks(playlist: YMPlaylist, tracks: List<YMTrack>): YMPlaylist? {
        val valid = tracks.filter { !it.isPlaceholder && !it.isSpacer }
        if (valid.isEmpty()) return playlist
        val uid = currentUid() ?: return null
        val cached = _playlistDetailsCache.value[playlist.kind] ?: playlist
        val initialRevision = cached.revision ?: 1
        val insertIndex = cached.tracks?.size ?: cached.resolvedTracks.size

        return try {
            val updated = networkClient.addTracksToPlaylist(
                uid = uid,
                kind = playlist.kind,
                revision = initialRevision,
                tracks = valid,
                atIndex = insertIndex
            )
            upsertSummary(updated)
            updateCachedPlaylist(updated)
            updated
        } catch (t: Throwable) {
            if (!isRevisionConflict(t)) {
                _actionError.value = "Ошибка добавления в плейлист: ${t.message ?: t::class.java.simpleName}"
                return null
            }
            // Retry once after fetching authoritative revision and track count
            return try {
                val fresh = networkClient.fetchPlaylistDetails(uid, playlist.kind, noCache = true)
                val updated = networkClient.addTracksToPlaylist(
                    uid = uid,
                    kind = playlist.kind,
                    revision = fresh.revision ?: 1,
                    tracks = valid,
                    atIndex = fresh.tracks?.size ?: fresh.resolvedTracks.size
                )
                upsertSummary(updated)
                updateCachedPlaylist(updated)
                updated
            } catch (retryErr: Throwable) {
                _actionError.value = "Конфликт ревизии плейлиста: ${retryErr.message ?: retryErr::class.java.simpleName}"
                null
            }
        }
    }

    suspend fun removeTrack(playlist: YMPlaylist, track: YMTrack, atIndexHint: Int): YMPlaylist? {
        val uid = currentUid() ?: return null
        val targetCleanId = track.cleanTrackId
        val cached = _playlistDetailsCache.value[playlist.kind] ?: playlist
        val initialRevision = cached.revision ?: 1
        val cachedShorts = cached.tracks.orEmpty()
        val resolvedIndex = if (atIndexHint in cachedShorts.indices &&
            OfflineTrackID.clean(cachedShorts[atIndexHint].track?.id ?: cachedShorts[atIndexHint].id) == targetCleanId
        ) {
            atIndexHint
        } else {
            cachedShorts.indexOfFirst {
                OfflineTrackID.clean(it.track?.id ?: it.id) == targetCleanId
            }
        }

        return try {
            if (resolvedIndex < 0) {
                throw IllegalStateException("Track not found at local index")
            }
            val updated = networkClient.removeTrackFromPlaylist(
                uid = uid,
                kind = playlist.kind,
                revision = initialRevision,
                atIndex = resolvedIndex
            )
            upsertSummary(updated)
            updateCachedPlaylist(updated)
            updated
        } catch (t: Throwable) {
            if (!isRevisionConflict(t) && resolvedIndex >= 0) {
                _actionError.value = "Ошибка удаления трека: ${t.message ?: t::class.java.simpleName}"
                return null
            }
            // Retry once with fresh details and cleanTrackId index resolution
            return try {
                val fresh = networkClient.fetchPlaylistDetails(uid, playlist.kind, noCache = true)
                val freshIdx = fresh.tracks.orEmpty().indexOfFirst {
                    OfflineTrackID.clean(it.track?.id ?: it.id) == targetCleanId
                }
                if (freshIdx < 0) {
                    updateCachedPlaylist(fresh)
                    upsertSummary(fresh)
                    return fresh
                }
                val updated = networkClient.removeTrackFromPlaylist(
                    uid = uid,
                    kind = playlist.kind,
                    revision = fresh.revision ?: 1,
                    atIndex = freshIdx
                )
                upsertSummary(updated)
                updateCachedPlaylist(updated)
                updated
            } catch (retryErr: Throwable) {
                _actionError.value = "Не удалось удалить трек: ${retryErr.message ?: retryErr::class.java.simpleName}"
                null
            }
        }
    }

    fun resetAll() {
        _playlists.value = emptyList()
        _playlistDetailsCache.value = emptyMap()
        _tracksPendingQuickCreate.value = null
        _actionError.value = null
        _isLoading.value = false
    }

    override suspend fun onSessionAuthenticated(uid: String) {
        fetchUserPlaylists(forceRefresh = true)
    }

    override suspend fun onSessionSignOut() {
        resetAll()
    }

    private fun currentUid(): String? = userIdProvider.currentUserId()

    private fun updateCachedPlaylist(playlist: YMPlaylist) {
        val currentMap = _playlistDetailsCache.value
        val existing = currentMap[playlist.kind]
        val merged = if (playlist.tracks == null && existing?.tracks != null) {
            playlist.copy(tracks = existing.tracks)
        } else {
            playlist
        }
        _playlistDetailsCache.value = currentMap + (playlist.kind to merged)
    }

    private fun upsertSummary(playlist: YMPlaylist) {
        val current = _playlists.value.toMutableList()
        val idx = current.indexOfFirst { it.kind == playlist.kind }
        if (idx >= 0) {
            current[idx] = playlist
        } else {
            current.add(0, playlist)
        }
        _playlists.value = current
    }

    private fun isRevisionConflict(t: Throwable): Boolean {
        return when (t) {
            is YMAPIException.HttpError -> t.statusCode == 409 || t.statusCode == 412
            is YMAPIException.ServerError -> t.name.contains("revision", ignoreCase = true) ||
                t.apiMessage.contains("revision", ignoreCase = true)
            else -> false
        }
    }
}
