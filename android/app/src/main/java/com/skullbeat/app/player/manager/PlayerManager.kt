package com.skullbeat.app.player.manager

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File
import com.skullbeat.app.data.extractor.YouTubeExtractor
import com.skullbeat.app.data.storage.PlayerSettings
import com.skullbeat.app.data.storage.RepeatState
import com.skullbeat.app.domain.models.Track
import com.skullbeat.app.domain.repository.MusicRepository
import com.skullbeat.app.player.audio.AudioNormalizer
import com.skullbeat.app.player.service.PlaybackService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlayerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val extractor: YouTubeExtractor,
    private val repository: MusicRepository,
    private val downloadedTracksManager: com.skullbeat.app.download.DownloadedTracksManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var retryCount = 0
    private var lastSavedSec = 0L
    private var lastSavedQueueKey: String? = null
    private val audioNormalizer = AudioNormalizer()
    private var preloadCacheDataSourceFactory: CacheDataSource.Factory? = null

    val exoPlayer: ExoPlayer by lazy {
        val httpDataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
        val defaultDataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)
        val resolvingFactory = ResolvingDataSource.Factory(
            defaultDataSourceFactory,
            object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    val uri = dataSpec.uri
                    if (uri.scheme == "skullbeat") {
                        val videoId = uri.getQueryParameter("id") ?: uri.authority.orEmpty()

                        // 1. Instant offline playback: check if downloaded locally
                        val localPath = downloadedTracksManager.getLocalFilePath(videoId)
                        if (localPath != null) {
                            val localFile = File(localPath)
                            if (localFile.exists() && localFile.length() > 0) {
                                return dataSpec.buildUpon()
                                    .setKey("audio_$videoId")
                                    .setUri(Uri.fromFile(localFile))
                                    .build()
                            }
                        }

                        // 2. Stream online via YouTube extractor
                        val streamUrl = runBlocking(Dispatchers.IO) {
                            extractor.resolveStreamUrl(videoId)
                        }
                        return dataSpec.buildUpon()
                            .setKey("audio_$videoId")
                            .setUri(Uri.parse(streamUrl))
                            .build()
                    }
                    return dataSpec
                }
            }
        )

        val playbackCache = getPlaybackCache(context)
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(playbackCache)
            .setUpstreamDataSourceFactory(resolvingFactory)
            .setCacheKeyFactory { dataSpec ->
                dataSpec.key ?: run {
                    val uri = dataSpec.uri
                    if (uri.scheme == "skullbeat") {
                        val videoId = uri.getQueryParameter("id") ?: uri.authority.orEmpty()
                        "audio_$videoId"
                    } else {
                        dataSpec.uri.toString()
                    }
                }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        preloadCacheDataSourceFactory = cacheDataSourceFactory

        val mediaSourceFactory = DefaultMediaSourceFactory(cacheDataSourceFactory)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,
                50_000,
                1_000,
                2_000
            )
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                addListener(playerListener)
                if (audioSessionId != 0 && audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                    audioNormalizer.attach(audioSessionId)
                }
            }
    }

    private val playerListener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            audioNormalizer.attach(audioSessionId)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playbackState.update {
                it.copy(
                    isPlaying = isPlaying,
                    isLoading = if (isPlaying) false else (it.isLoading && (exoPlayer.playbackState == Player.STATE_BUFFERING || exoPlayer.playbackState == Player.STATE_IDLE || exoPlayer.playWhenReady))
                )
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                    _playbackState.update { it.copy(isLoading = true) }
                }
                Player.STATE_READY -> {
                    retryCount = 0
                    if (exoPlayer.audioSessionId != 0 && exoPlayer.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                        audioNormalizer.attach(exoPlayer.audioSessionId)
                    }
                    val duration = if (exoPlayer.duration > 0) exoPlayer.duration else 0L
                    _playbackState.update {
                        it.copy(
                            durationMs = duration,
                            isLoading = false,
                            isPlaying = exoPlayer.isPlaying || exoPlayer.playWhenReady,
                            error = null
                        )
                    }
                    prefetchNextTracks()
                }
                Player.STATE_ENDED -> {
                    _playbackState.update { it.copy(isLoading = false) }
                    handleTrackEnded()
                }
                Player.STATE_IDLE -> {
                    if (_playbackState.value.currentTrack == null || !exoPlayer.playWhenReady) {
                        _playbackState.update { it.copy(isLoading = false) }
                    }
                }
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val currentTrack = _playbackState.value.currentTrack
            if (currentTrack != null && retryCount < 1) {
                retryCount++
                scope.launch {
                    extractor.invalidateCache(currentTrack.videoId)
                    playTrack(currentTrack, _playbackState.value.tracks, _playbackState.value.contextType, _playbackState.value.contextId)
                }
            } else {
                _playbackState.update { it.copy(error = error.localizedMessage ?: "Playback error") }
                next()
            }
        }
    }

    init {
        startProgressTicker()
        restoreSettingsAndLastTrack()
    }

    private fun startProgressTicker() {
        scope.launch {
            while (true) {
                delay(250)
                try {
                    if (exoPlayer.isPlaying) {
                        val pos = exoPlayer.currentPosition
                        val dur = if (exoPlayer.duration > 0) exoPlayer.duration else _playbackState.value.durationMs
                        _playbackState.update {
                            it.copy(currentPositionMs = pos, durationMs = dur)
                        }

                        val currentSec = pos / 1000
                        if (currentSec - lastSavedSec >= 5) {
                            lastSavedSec = currentSec
                            val track = _playbackState.value.currentTrack
                            if (track != null) {
                                repository.savePlaybackState(track.videoId, pos)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Ignore transient player state errors during transitions
                }
            }
        }
    }

    private fun restoreSettingsAndLastTrack() {
        scope.launch {
            val settings = repository.settingsFlow.firstOrNull() ?: return@launch
            _playbackState.update {
                it.copy(
                    isShuffle = settings.shuffle,
                    repeatMode = settings.repeatMode,
                    volume = settings.volume
                )
            }
            exoPlayer.volume = settings.volume

            val savedTrackId = settings.lastTrackId
            if (!savedTrackId.isNullOrBlank()) {
                val track = repository.getTrack(savedTrackId)
                if (track != null) {
                    _playbackState.update {
                        it.copy(
                            currentTrack = track,
                            tracks = listOf(track),
                            currentIndex = 0,
                            currentPositionMs = settings.lastPositionMs,
                            durationMs = track.durationSec * 1000L
                        )
                    }
                    val mediaItem = buildMediaItem(track)
                    exoPlayer.setMediaItem(mediaItem)
                    exoPlayer.seekTo(settings.lastPositionMs)
                    exoPlayer.pause()
                }
            }
        }
    }

    fun playTrack(
        track: Track,
        contextTracks: List<Track>,
        contextType: PlaybackContextType = PlaybackContextType.QUEUE,
        contextId: String? = null,
        isUserQueued: Boolean = false,
        initialIndex: Int? = null
    ) {
        val current = _playbackState.value.currentTrack
        if (current?.videoId == track.videoId && (initialIndex == null || initialIndex == _playbackState.value.currentIndex)) {
            if (!exoPlayer.isPlaying) {
                if (exoPlayer.playbackState == Player.STATE_IDLE) {
                    val mediaItem = buildMediaItem(track)
                    exoPlayer.setMediaItem(mediaItem)
                    exoPlayer.prepare()
                }
                _playbackState.update { it.copy(isPlaying = true, isLoading = true) }
                exoPlayer.play()
                try {
                    val serviceIntent = Intent(context, PlaybackService::class.java)
                    context.startService(serviceIntent)
                } catch (_: Exception) {
                }
            }
            return
        }

        val tracks = if (contextTracks.isEmpty()) listOf(track) else contextTracks
        val index = if (initialIndex != null && initialIndex in tracks.indices) {
            initialIndex
        } else if (isUserQueued) {
            val found = tracks.indexOfFirst { it.videoId == track.videoId }
            if (found >= 0) found else _playbackState.value.currentIndex
        } else {
            tracks.indexOfFirst { it.videoId == track.videoId }.let { if (it >= 0) it else 0 }
        }

        val shuffleOrder = if (_playbackState.value.isShuffle && !isUserQueued) {
            QueueHelper.generateShuffleOrder(tracks.size, index)
        } else {
            _playbackState.value.shuffleOrder
        }

        _playbackState.update {
            it.copy(
                currentTrack = track,
                tracks = tracks,
                currentIndex = index,
                contextType = contextType,
                contextId = contextId,
                shuffleOrder = shuffleOrder,
                shufflePosition = if (isUserQueued) it.shufflePosition else 0,
                isPlaying = true,
                isLoading = true,
                error = null
            )
        }

        val mediaItem = buildMediaItem(track)
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        exoPlayer.play()
        if (exoPlayer.audioSessionId != 0 && exoPlayer.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            audioNormalizer.attach(exoPlayer.audioSessionId)
        }

        try {
            val serviceIntent = Intent(context, PlaybackService::class.java)
            context.startService(serviceIntent)
        } catch (_: Exception) {
        }

        scope.launch(Dispatchers.IO) {
            repository.recordPlay(track)
            val queueKey = "${tracks.size}:${tracks.firstOrNull()?.videoId}:${tracks.lastOrNull()?.videoId}"
            if (queueKey != lastSavedQueueKey) {
                lastSavedQueueKey = queueKey
                repository.saveQueue(tracks)
            }
            repository.savePlaybackState(track.videoId, 0L)
        }
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) {
            exoPlayer.pause()
            _playbackState.update { it.copy(isPlaying = false, isLoading = false) }
            val track = _playbackState.value.currentTrack
            if (track != null) {
                scope.launch {
                    repository.savePlaybackState(track.videoId, exoPlayer.currentPosition)
                }
            }
        } else {
            if (exoPlayer.playbackState == Player.STATE_IDLE && _playbackState.value.currentTrack != null) {
                val mediaItem = buildMediaItem(_playbackState.value.currentTrack!!)
                exoPlayer.setMediaItem(mediaItem)
                exoPlayer.prepare()
            }
            exoPlayer.play()
            _playbackState.update { it.copy(isPlaying = true, isLoading = exoPlayer.playbackState == Player.STATE_BUFFERING) }
            try {
                val serviceIntent = Intent(context, PlaybackService::class.java)
                context.startService(serviceIntent)
            } catch (_: Exception) {
            }
        }
    }

    fun seekTo(positionMs: Long) {
        exoPlayer.seekTo(positionMs)
        _playbackState.update { it.copy(currentPositionMs = positionMs) }
    }

    fun addToUserQueue(track: Track) {
        _playbackState.update { state ->
            state.copy(userQueue = state.userQueue + track)
        }
        prefetchNextTracks()
    }

    fun removeFromUserQueue(index: Int) {
        _playbackState.update { state ->
            val list = state.userQueue.toMutableList()
            if (index in list.indices) list.removeAt(index)
            state.copy(userQueue = list)
        }
    }

    fun removeTrackFromUserQueue(track: Track): Boolean {
        var removed = false
        _playbackState.update { state ->
            val list = state.userQueue.toMutableList()
            val idx = list.indexOfLast { it.videoId == track.videoId }
            if (idx != -1) {
                list.removeAt(idx)
                removed = true
            }
            state.copy(userQueue = list)
        }
        return removed
    }

    fun removeLastFromUserQueue() {
        _playbackState.update { state ->
            val list = state.userQueue.toMutableList()
            if (list.isNotEmpty()) {
                list.removeAt(list.lastIndex)
            }
            state.copy(userQueue = list)
        }
    }

    fun clearUserQueue() {
        _playbackState.update { it.copy(userQueue = emptyList()) }
    }

    fun setLoopMode(mode: LoopMode) {
        val count = when (mode) {
            LoopMode.OFF -> 0
            LoopMode.INFINITE -> -1
            LoopMode.ONE_TIME -> 1
            LoopMode.TWO_TIMES -> 2
        }
        _playbackState.update { it.copy(loopMode = mode, remainingLoops = count) }
    }

    fun next() {
        // User manual skip turns off active single/double loop
        if (_playbackState.value.loopMode != LoopMode.OFF) {
            _playbackState.update { it.copy(loopMode = LoopMode.OFF, remainingLoops = 0) }
        }
        advanceToNext()
    }

    private fun advanceToNext() {
        val state = _playbackState.value

        // 1. Priority Spotify User Queue
        if (state.userQueue.isNotEmpty()) {
            val nextTrack = state.userQueue.first()
            val remainingQueue = state.userQueue.drop(1)
            _playbackState.update { it.copy(userQueue = remainingQueue) }
            playTrack(
                track = nextTrack,
                contextTracks = state.tracks,
                contextType = state.contextType,
                contextId = state.contextId,
                isUserQueued = true
            )
            return
        }

        // 2. Fallback to Playlist when Queue is empty
        val tracks = state.tracks
        if (tracks.isEmpty()) {
            exoPlayer.pause()
            return
        }

        // If random / shuffle selected -> pick random song in playlist
        if (state.isShuffle && state.shuffleOrder.isNotEmpty()) {
            val nextShufflePos = state.shufflePosition + 1
            if (nextShufflePos < state.shuffleOrder.size) {
                val nextTrackIndex = state.shuffleOrder[nextShufflePos]
                val nextTrack = tracks[nextTrackIndex]
                _playbackState.update { it.copy(shufflePosition = nextShufflePos) }
                playTrack(nextTrack, tracks, state.contextType, state.contextId, initialIndex = nextTrackIndex)
                return
            } else if (state.repeatMode == RepeatState.ALL) {
                val newShuffleOrder = QueueHelper.generateShuffleOrder(tracks.size, 0)
                val nextTrack = tracks[newShuffleOrder[0]]
                _playbackState.update { it.copy(shuffleOrder = newShuffleOrder, shufflePosition = 0) }
                playTrack(nextTrack, tracks, state.contextType, state.contextId, initialIndex = newShuffleOrder[0])
                return
            }
        } else {
            // If random is not selected -> go by playlist order
            val nextIndex = state.currentIndex + 1
            if (nextIndex < tracks.size) {
                playTrack(tracks[nextIndex], tracks, state.contextType, state.contextId, initialIndex = nextIndex)
                return
            } else if (state.repeatMode == RepeatState.ALL) {
                playTrack(tracks[0], tracks, state.contextType, state.contextId, initialIndex = 0)
                return
            }
        }

        // End of list: check artist radio auto-play if context is ARTIST
        if (state.contextType == PlaybackContextType.ARTIST && state.currentTrack != null) {
            scope.launch {
                val moreSongs = repository.getArtistSongs(state.currentTrack.cleanArtist, state.currentTrack.videoId, limit = 20)
                if (moreSongs.isNotEmpty()) {
                    val combined = tracks + moreSongs
                    playTrack(moreSongs[0], combined, PlaybackContextType.ARTIST, state.contextId)
                    return@launch
                }
                exoPlayer.pause()
            }
        } else {
            exoPlayer.pause()
        }
    }

    fun previous() {
        if (exoPlayer.currentPosition > 3000L) {
            exoPlayer.seekTo(0)
            return
        }

        val state = _playbackState.value
        val tracks = state.tracks
        if (tracks.isEmpty()) return

        if (state.isShuffle && state.shuffleOrder.isNotEmpty()) {
            val prevShufflePos = state.shufflePosition - 1
            if (prevShufflePos >= 0) {
                val prevTrackIndex = state.shuffleOrder[prevShufflePos]
                val prevTrack = tracks[prevTrackIndex]
                _playbackState.update { it.copy(shufflePosition = prevShufflePos) }
                playTrack(prevTrack, tracks, state.contextType, state.contextId, initialIndex = prevTrackIndex)
                return
            } else if (state.repeatMode == RepeatState.ALL) {
                val lastShufflePos = state.shuffleOrder.lastIndex
                val prevTrackIndex = state.shuffleOrder[lastShufflePos]
                val prevTrack = tracks[prevTrackIndex]
                _playbackState.update { it.copy(shufflePosition = lastShufflePos) }
                playTrack(prevTrack, tracks, state.contextType, state.contextId, initialIndex = prevTrackIndex)
                return
            } else {
                exoPlayer.seekTo(0)
                return
            }
        }

        val prevIndex = state.currentIndex - 1
        if (prevIndex >= 0) {
            playTrack(tracks[prevIndex], tracks, state.contextType, state.contextId, initialIndex = prevIndex)
        } else if (state.repeatMode == RepeatState.ALL && tracks.isNotEmpty()) {
            playTrack(tracks[tracks.size - 1], tracks, state.contextType, state.contextId, initialIndex = tracks.size - 1)
        } else {
            exoPlayer.seekTo(0)
        }
    }

    fun toggleShuffle() {
        setShuffle(!_playbackState.value.isShuffle)
    }

    fun setShuffle(enabled: Boolean) {
        if (_playbackState.value.isShuffle == enabled) return
        val newShuffle = enabled
        val tracks = _playbackState.value.tracks
        val currentIndex = _playbackState.value.currentIndex
        val shuffleOrder = if (newShuffle) {
            QueueHelper.generateShuffleOrder(tracks.size, currentIndex)
        } else {
            emptyList()
        }

        _playbackState.update {
            it.copy(isShuffle = newShuffle, shuffleOrder = shuffleOrder, shufflePosition = 0)
        }
        scope.launch {
            repository.setShuffle(newShuffle)
            prefetchNextTracks()
        }
    }

    fun toggleRepeat() {
        val nextRepeat = when (_playbackState.value.repeatMode) {
            RepeatState.OFF -> RepeatState.ALL
            RepeatState.ALL -> RepeatState.ONE
            RepeatState.ONE -> RepeatState.OFF
        }
        _playbackState.update { it.copy(repeatMode = nextRepeat) }
        scope.launch {
            repository.setRepeatMode(nextRepeat)
        }
    }

    fun updateColors(primary: Long, secondary: Long) {
        _playbackState.update { it.copy(primaryColor = primary, secondaryColor = secondary) }
    }

    fun updateArtworkData(artworkBytes: ByteArray) {
        try {
            val currentMediaItem = exoPlayer.currentMediaItem ?: return
            val updatedMetadata = currentMediaItem.mediaMetadata.buildUpon()
                .setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .build()
            val updatedMediaItem = currentMediaItem.buildUpon()
                .setMediaMetadata(updatedMetadata)
                .build()
            exoPlayer.replaceMediaItem(exoPlayer.currentMediaItemIndex, updatedMediaItem)
        } catch (_: Exception) {
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        exoPlayer.volume = clamped
        _playbackState.update { it.copy(volume = clamped) }
        scope.launch {
            repository.setVolume(clamped)
        }
    }

    private fun handleTrackEnded() {
        val state = _playbackState.value

        // Check loop button rules:
        // 1. Infinite loop: continuous replay
        // 2. Loop 1 time: replay once, then turn loop off
        // 3. Loop 2 times: replay twice, then turn loop off
        when (state.loopMode) {
            LoopMode.INFINITE -> {
                exoPlayer.seekTo(0)
                exoPlayer.play()
                return
            }
            LoopMode.ONE_TIME -> {
                _playbackState.update { it.copy(loopMode = LoopMode.OFF, remainingLoops = 0) }
                exoPlayer.seekTo(0)
                exoPlayer.play()
                return
            }
            LoopMode.TWO_TIMES -> {
                _playbackState.update { it.copy(loopMode = LoopMode.ONE_TIME, remainingLoops = 1) }
                exoPlayer.seekTo(0)
                exoPlayer.play()
                return
            }
            LoopMode.OFF -> {
                // If legacy repeat ONE was set
                if (state.repeatMode == RepeatState.ONE) {
                    exoPlayer.seekTo(0)
                    exoPlayer.play()
                    return
                }
            }
        }

        advanceToNext()
    }

    private fun prefetchNextTracks() {
        val state = _playbackState.value
        val nextTrack = if (state.userQueue.isNotEmpty()) {
            state.userQueue.first()
        } else {
            val tracks = state.tracks
            if (tracks.isEmpty()) null
            else {
                val nextIndex = if (state.isShuffle && state.shuffleOrder.isNotEmpty()) {
                    val pos = state.shufflePosition + 1
                    if (pos < state.shuffleOrder.size) state.shuffleOrder[pos] else null
                } else {
                    val idx = state.currentIndex + 1
                    if (idx < tracks.size) idx else null
                }
                if (nextIndex != null && nextIndex in tracks.indices) tracks[nextIndex] else null
            }
        }

        if (nextTrack != null) {
            prefetchTrack(nextTrack, preloadBytes = true)
        }
    }

    fun prefetchTrack(track: Track, preloadBytes: Boolean = false) {
        if (track.videoId.isBlank()) return
        scope.launch(Dispatchers.IO) {
            try {
                if (downloadedTracksManager.getLocalFilePath(track.videoId) != null) return@launch
                extractor.resolveStreamUrl(track.videoId)
                if (preloadBytes) {
                    val factory = preloadCacheDataSourceFactory ?: return@launch
                    val cacheKey = "audio_${track.videoId}"
                    val cache = getPlaybackCache(context)
                    if (cache.getCachedBytes(cacheKey, 0L, 256 * 1024L) >= 256 * 1024L) return@launch
                    val dataSpec = DataSpec.Builder()
                        .setUri(Uri.parse("skullbeat://audio?id=${track.videoId}"))
                        .setKey(cacheKey)
                        .setLength(512 * 1024L)
                        .build()
                    CacheWriter(factory.createDataSource(), dataSpec, null, null).cache()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildMediaItem(track: Track): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
        if (track.thumbnailUrl.isNotBlank()) {
            metadataBuilder.setArtworkUri(Uri.parse(track.thumbnailUrl))
        }

        return MediaItem.Builder()
            .setMediaId(track.videoId)
            .setUri(Uri.parse("skullbeat://audio?id=${track.videoId}"))
            .setCustomCacheKey("audio_${track.videoId}")
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    fun release() {
        try {
            audioNormalizer.release()
        } catch (_: Exception) {
        }
        exoPlayer.release()
    }

    companion object {
        @Volatile
        private var sharedPlaybackCache: SimpleCache? = null

        fun getPlaybackCache(context: Context): SimpleCache {
            return sharedPlaybackCache ?: synchronized(this) {
                sharedPlaybackCache ?: run {
                    val cacheDir = File(context.cacheDir, "playback_assets")
                    if (!cacheDir.exists()) cacheDir.mkdirs()
                    val evictor = LeastRecentlyUsedCacheEvictor(1024L * 1024 * 1024L) // 1GB Limit
                    val databaseProvider = StandaloneDatabaseProvider(context)
                    SimpleCache(cacheDir, evictor, databaseProvider).also {
                        sharedPlaybackCache = it
                    }
                }
            }
        }
    }
}
