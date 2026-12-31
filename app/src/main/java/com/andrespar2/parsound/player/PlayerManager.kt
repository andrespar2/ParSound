package com.andrespar2.parsound.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.util.LruCache
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import com.andrespar2.parsound.data.local.SongEntity
import com.andrespar2.parsound.data.lyrics.LyricsExtractor
import com.andrespar2.parsound.data.prefs.ParSoundPreferences
import com.andrespar2.parsound.data.repo.MusicRepository
import com.andrespar2.parsound.player.dj.DjEffectPlayer
import com.andrespar2.parsound.player.dj.DjEngine
import com.andrespar2.parsound.player.dj.DjSettings
import com.andrespar2.parsound.player.dj.DjTransitionPlan
import com.andrespar2.parsound.service.PlaybackService
import com.andrespar2.parsound.widget.ParSoundWidget
import com.andrespar2.parsound.widget.WidgetSnapshot
import com.andrespar2.parsound.widget.WidgetStateStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

@Singleton
class PlayerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: MusicRepository,
    private val preferences: ParSoundPreferences,
    private val equalizer: EqualizerController,
    private val djEngine: DjEngine,
    private val djEffectPlayer: DjEffectPlayer,
    val player: CrossfadePlayer
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val paletteCache = LruCache<Long, PaletteColors>(24)
    private val restoreMutex = Mutex()

    private val _queue = MutableStateFlow<List<SongEntity>>(emptyList())
    val queue: StateFlow<List<SongEntity>> = _queue.asStateFlow()

    private val _currentSong = MutableStateFlow<SongEntity?>(null)
    val currentSong: StateFlow<SongEntity?> = _currentSong.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _shuffle = MutableStateFlow(false)
    val shuffle: StateFlow<Boolean> = _shuffle.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _palette = MutableStateFlow(PaletteColors.Default)
    val palette: StateFlow<PaletteColors> = _palette.asStateFlow()

    private val _sleepEndsAt = MutableStateFlow(0L)
    val sleepEndsAt: StateFlow<Long> = _sleepEndsAt.asStateFlow()

    private val _sleepRemaining = MutableStateFlow(0L)
    val sleepRemaining: StateFlow<Long> = _sleepRemaining.asStateFlow()

    private val _volumeLevel = MutableStateFlow(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    val volumeLevel: StateFlow<Int> = _volumeLevel.asStateFlow()
    val maxVolume: Int get() = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private val _djStatus = MutableStateFlow<String?>(null)
    /** Estado legible del DJ (BPM/clave/energia) para mostrar en la interfaz. */
    val djStatus: StateFlow<String?> = _djStatus.asStateFlow()
    private val _djEnabled = MutableStateFlow(false)
    val djEnabled: StateFlow<Boolean> = _djEnabled.asStateFlow()

    private var songsById: Map<Long, SongEntity> = emptyMap()
    private var lastHistorySongId = -1L
    private var lastPersistAt = 0L
    private var lastWidgetProgressAt = 0L
    private var lastWidgetSongId = -1L
    private var lastWidgetPlaying: Boolean? = null
    private var lastObservedPlaying = false
    private var shufflePreference = false
    private var crossfadeValue = 0
    private var sleepTimerJob: Job? = null
    private var restoreAttempted = false
    private var clearingQueue = false
    private var persistedQueue: List<String> = emptyList()
    private var persistedIndex = 0
    private var paletteJob: Job? = null
    private var djSettings = DjSettings()
    private var djPlanJob: Job? = null
    private var djLastOptimizedSongId = -1L
    private var djReordering = false
    private var wasCrossfading = false
    private var mediaController: MediaController? = null
    private var mediaControllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null

    init {
        scope.launch {
            preferences.crossfadeMs.collect {
                crossfadeValue = it.coerceIn(0, 12_000)
                player.setCrossfadeMillis(crossfadeValue)
            }
        }
        scope.launch {
            preferences.pauseOnDisconnect.collect { player.setPauseOnDisconnect(it) }
        }
        scope.launch {
            preferences.shuffleEnabled.collect { enabled ->
                shufflePreference = enabled
                if (enabled != player.shuffleModeEnabled) {
                    player.shuffleModeEnabled = enabled
                    _shuffle.value = enabled
                }
            }
        }
        scope.launch {
            preferences.repeatMode.collect { mode ->
                if (mode != player.repeatMode) player.repeatMode = mode
                _repeatMode.value = mode
            }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(
                preferences.playbackSpeed,
                preferences.pitch
            ) { speed, pitch -> speed to pitch }.collect { (speed, pitch) ->
                val parameters = PlaybackParameters(speed, pitch)
                if (parameters != player.playbackParameters) player.playbackParameters = parameters
            }
        }

        scope.launch {
            preferences.djEnabled.collect { value -> updateDjSettings { it.copy(enabled = value) } }
        }
        scope.launch {
            preferences.djTransitionMs.collect { value ->
                updateDjSettings { it.copy(transitionMs = value) }
            }
        }
        scope.launch {
            preferences.djIntensity.collect { value ->
                updateDjSettings { it.copy(intensity = value) }
            }
        }
        scope.launch {
            preferences.djStyle.collect { value ->
                updateDjSettings { it.copy(energetic = value == 1) }
            }
        }
        scope.launch {
            preferences.djEffectsEnabled.collect { value ->
                updateDjSettings { it.copy(effectsEnabled = value) }
            }
        }
        scope.launch {
            preferences.djEffectFrequency.collect { value ->
                updateDjSettings { it.copy(effectFrequency = value) }
            }
        }
        player.onDjEffect = { effect ->
            djEffectPlayer.play(effect, djSettings.intensity, 0.55f)
        }

        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                syncFromPlayer()
            }
        })
        player.setAudioSessionListener { session ->
            equalizer.attachSession(session)
        }
        player.setStateListener {
            syncFromPlayer()
        }
        scope.launch {
            // Si la biblioteca todavía no estaba lista al arrancar, reintenta la sesión.
            repository.songs.collect { songs ->
                if (songs.isNotEmpty() && !restoreAttempted) restoreSessionOnce()
            }
        }
        scope.launch { tickerLoop() }
    }

    private suspend fun tickerLoop() {
        while (scope.isActive) {
            if (player.playWhenReady || player.isPlaying || player.playbackState == Player.STATE_READY) {
                syncPosition()
                persistProgressIfNeeded()
                updateWidgetProgressIfNeeded()
            }
            updateVolume()
            updateSleepRemaining()
            delay(200)
        }
    }

    private fun syncFromPlayer() {
        _isPlaying.value = player.isPlaying
        if (lastObservedPlaying && !player.isPlaying) persistSessionAsync()
        lastObservedPlaying = player.isPlaying
        val crossfadingNow = player.isCrossfading()
        if (wasCrossfading && !crossfadingNow && djSettings.enabled) {
            djLastOptimizedSongId = -1L
            scheduleDjRefresh(reorder = true)
        }
        wasCrossfading = crossfadingNow
        _playbackState.value = player.playbackState
        _repeatMode.value = player.repeatMode
        _shuffle.value = player.shuffleModeEnabled
        _error.value = player.playerError?.let { playbackError ->
            "No se pudo reproducir esta canción (${playbackError.errorCodeName}). " +
                "Comprueba que el archivo siga disponible y vuelve a analizar la biblioteca."
        }
        syncPosition()
        syncQueue()
        val mediaId = player.currentMediaItem?.mediaId?.toLongOrNull()
        val song = mediaId?.let { songsById[it] }
        if (song != null && song.id != _currentSong.value?.id) {
            _currentSong.value = song
            onSongChanged(song)
        }
        if (player.isPlaying && song != null && song.id != lastHistorySongId) {
            lastHistorySongId = song.id
            scope.launch { repository.addHistory(song.id) }
        }
        updateWidgetIfNeeded()
    }

    private fun syncQueue() {
        if (songsById.isEmpty()) {
            _queue.value = emptyList()
            return
        }
        val synced = buildList {
            for (i in 0 until player.mediaItemCount) {
                val id = player.getMediaItemAt(i).mediaId.toLongOrNull() ?: continue
                songsById[id]?.let { add(it) }
            }
        }
        if (synced.map { it.id } != _queue.value.map { it.id }) {
            _queue.value = synced
            if (djSettings.enabled && !djReordering) scheduleDjRefresh(reorder = false)
        }
    }

    private fun syncPosition() {
        val position = player.currentPosition.coerceAtLeast(0L)
        _positionMs.value = position
        val playerDuration = player.duration
        val songDuration = _currentSong.value?.durationMs ?: 0L
        _durationMs.value = when {
            playerDuration > 0 && playerDuration != androidx.media3.common.C.TIME_UNSET -> playerDuration
            songDuration > 0 -> songDuration
            else -> 0L
        }
    }

    private fun onSongChanged(song: SongEntity) {
        persistSessionAsync()
        paletteJob?.cancel()
        paletteJob = scope.launch {
            val cached = paletteCache.get(song.id)
            val colors = cached ?: withContext(Dispatchers.IO) { extractPalette(song) }
            paletteCache.put(song.id, colors)
            _palette.value = colors
            updateWidget(force = true)
        }
        lastHistorySongId = -1L
        djLastOptimizedSongId = -1L
        scheduleDjRefresh(reorder = true)
        loadEmbeddedLyricsIfNeeded(song)
    }

    private fun loadEmbeddedLyricsIfNeeded(song: SongEntity) {
        if (!song.lrc.isNullOrBlank() || song.uri.isBlank()) return
        scope.launch {
            val lyrics = withContext(Dispatchers.IO) {
                runCatching {
                    LyricsExtractor.extract(context, Uri.parse(song.uri), song.fileName)
                }.getOrNull()
            }
            if (lyrics.isNullOrBlank()) return@launch
            repository.updateLyrics(song.id, lyrics)
            val updated = song.copy(lrc = lyrics)
            songsById = songsById + (song.id to updated)
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = updated
            }
            _queue.value = _queue.value.map {
                if (it.id == song.id) updated else it
            }
        }
    }

    private fun extractPalette(song: SongEntity): PaletteColors {
        val bitmap = loadArtwork(song.artworkUri)
            ?: return PaletteColors.Default
        return runCatching {
            val palette = Palette.from(bitmap).maximumColorCount(20).generate()
            val dominant = palette.dominantSwatch?.rgb
            val vibrant = palette.vibrantSwatch?.rgb ?: palette.lightVibrantSwatch?.rgb
            val dark = palette.darkMutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb
            val muted = palette.mutedSwatch?.rgb
            val start = darken(dark ?: dominant ?: 0xFF10151F.toInt(), 0.55f)
            val end = darken(muted ?: dominant ?: 0xFF1B2230.toInt(), 0.30f)
            val accent = vibrant ?: palette.darkVibrantSwatch?.rgb ?: 0xFF8AB4F8.toInt()
            val accentSoft = blend(accent, 0xFF0B0E15.toInt(), 0.45f)
            PaletteColors(
                backgroundStart = start,
                backgroundEnd = end,
                accent = accent,
                accentSoft = accentSoft,
                onBackground = 0xFFF5F7FB.toInt()
            )
        }.getOrDefault(PaletteColors.Default).also { bitmap.recycle() }
    }

    private fun loadArtwork(uriString: String?): Bitmap? {
        if (uriString.isNullOrBlank()) return null
        return runCatching {
            val uri = Uri.parse(uriString)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 320 || bounds.outHeight / sample > 320) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            openStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull()
    }

    private fun openStream(uri: Uri): java.io.InputStream? = when (uri.scheme) {
        "content" -> context.contentResolver.openInputStream(uri)
        "file" -> runCatching { java.io.File(uri.path ?: return null).inputStream() }.getOrNull()
        else -> runCatching { java.io.File(uri.toString()).inputStream() }.getOrNull()
    }

    private fun updateWidgetIfNeeded() {
        val song = _currentSong.value ?: return
        val playing = player.isPlaying
        if (song.id == lastWidgetSongId && playing == lastWidgetPlaying) return
        lastWidgetSongId = song.id
        lastWidgetPlaying = playing
        updateWidget(force = false)
    }

    private fun updateWidgetProgressIfNeeded() {
        if (!player.isPlaying) return
        val now = System.currentTimeMillis()
        if (now - lastWidgetProgressAt < 20_000) return
        lastWidgetProgressAt = now
        updateWidget()
    }

    fun updateWidget(force: Boolean = false) {
        val song = _currentSong.value
        val colors = _palette.value
        val duration = when {
            _durationMs.value > 0 -> _durationMs.value
            else -> song?.durationMs ?: 0L
        }
        val snapshot = WidgetSnapshot(
            title = song?.title ?: "ParSound",
            artist = song?.artist ?: "Añade música a tu biblioteca",
            isPlaying = player.isPlaying,
            artworkPath = song?.artworkUri,
            accent = colors.accent,
            background = colors.backgroundStart,
            songId = song?.id ?: 0L,
            positionMs = if (song != null) player.currentPosition.coerceAtLeast(0L) else 0L,
            durationMs = duration
        )
        WidgetStateStore.save(context, snapshot)
        ParSoundWidget.updateAll(context)
    }

    // ---------------------------------------------------------------------
    // DJ virtual
    // ---------------------------------------------------------------------

    private fun updateDjSettings(transform: (DjSettings) -> DjSettings) {
        val previous = djSettings
        val updated = transform(previous)
        if (updated == previous) return
        djSettings = updated
        _djEnabled.value = updated.enabled
        player.setDjMode(updated.enabled)
        if (!updated.enabled) {
            djPlanJob?.cancel()
            djPlanJob = null
            player.setDjPlan(null)
            djEffectPlayer.stop()
            _djStatus.value = null
            djLastOptimizedSongId = -1L
        } else {
            if (previous.enabled != updated.enabled) djLastOptimizedSongId = -1L
            scheduleDjRefresh(reorder = previous.enabled != updated.enabled)
        }
    }

    private fun scheduleDjRefresh(reorder: Boolean = false) {
        if (!djSettings.enabled) return
        djPlanJob?.cancel()
        djPlanJob = scope.launch {
            delay(150)
            runCatching { refreshDjPlanNow(reorder) }.onFailure {
                if (it !is kotlinx.coroutines.CancellationException) {
                    android.util.Log.w("ParSoundDj", "No se pudo preparar la transicion", it)
                }
            }
        }
    }

    private fun songAtQueueIndex(index: Int): SongEntity? {
        if (index !in 0 until player.mediaItemCount) return null
        val id = player.getMediaItemAt(index).mediaId.toLongOrNull() ?: return null
        return songsById[id]
    }

    private fun djNextIndex(currentIndex: Int, total: Int): Int = when {
        total < 2 -> -1
        player.repeatMode == Player.REPEAT_MODE_ONE -> -1
        currentIndex + 1 < total -> currentIndex + 1
        player.repeatMode == Player.REPEAT_MODE_ALL -> 0
        else -> -1
    }

    private fun upcomingDjIndices(currentIndex: Int, total: Int, limit: Int): List<Int> {
        if (total < 2 || player.repeatMode == Player.REPEAT_MODE_ONE) return emptyList()
        val result = ArrayList<Int>(limit)
        var index = currentIndex
        repeat(limit) {
            index = when {
                index + 1 < total -> index + 1
                player.repeatMode == Player.REPEAT_MODE_ALL -> 0
                else -> return result
            }
            if (index == currentIndex || index in result) return result
            result.add(index)
        }
        return result
    }

    private suspend fun refreshDjPlanNow(allowReorder: Boolean) {
        if (!djSettings.enabled) return
        val total = player.mediaItemCount
        val currentIndex = player.currentMediaItemIndex
        val currentSong = songAtQueueIndex(currentIndex) ?: return
        val nextIndex = djNextIndex(currentIndex, total)
        if (nextIndex < 0) {
            player.setDjPlan(null)
            return
        }
        val nextSong = songAtQueueIndex(nextIndex) ?: return

        // Plan de respaldo inmediato con lo que ya este analizado en Room.
        val cachedCurrent = djEngine.analysisFor(currentSong.id)
        val cachedNext = djEngine.analysisFor(nextSong.id)
        player.setDjPlan(
            djEngine.buildPlan(
                fromIndex = currentIndex,
                incomingIndex = nextIndex,
                fromSong = currentSong,
                toSong = nextSong,
                a = cachedCurrent,
                b = cachedNext,
                settings = djSettings
            )
        )

        // Analisis incremental: solo se decodifica lo que no este en la cache.
        val currentAnalysis = djEngine.getOrAnalyze(currentSong)
        if (!djSettings.enabled) return
        if (player.currentMediaItem?.mediaId != currentSong.id.toString()) return

        val candidateIndices = upcomingDjIndices(currentIndex, total, MAX_DJ_CANDIDATES)
        val analyses = HashMap<Long, com.andrespar2.parsound.data.local.SongAnalysisEntity?>()
        analyses[currentSong.id] = currentAnalysis
        for (index in candidateIndices) {
            val song = songAtQueueIndex(index) ?: continue
            if (!analyses.containsKey(song.id)) {
                analyses[song.id] = djEngine.getOrAnalyze(song)
            }
            if (!djSettings.enabled) return
        }
        if (player.currentMediaItem?.mediaId != currentSong.id.toString()) return

        // Seleccion inteligente de la siguiente cancion (una vez por pista).
        if (allowReorder && !player.isCrossfading() && currentAnalysis != null &&
            currentAnalysis.validBpm > 0f && candidateIndices.size >= 2 &&
            djLastOptimizedSongId != currentSong.id
        ) {
            djLastOptimizedSongId = currentSong.id
            val candidates = candidateIndices.map { index ->
                val song = songAtQueueIndex(index)
                DjEngine.Candidate(index, song?.let { analyses[it.id] })
            }
            val betterIndex = djEngine.pickBetterCandidate(
                currentIndex = currentIndex,
                currentBpm = currentAnalysis.validBpm,
                currentCamelot = currentAnalysis.camelot,
                currentEnergy = currentAnalysis.energy,
                currentDurationMs = currentSong.durationMs,
                candidates = candidates,
                settings = djSettings
            )
            if (betterIndex != null && betterIndex > currentIndex + 1 &&
                betterIndex < player.mediaItemCount
            ) {
                android.util.Log.i(
                    "ParSoundDj",
                    "Seleccion inteligente: adelanta indice $betterIndex tras $currentIndex"
                )
                djReordering = true
                try {
                    player.moveMediaItem(betterIndex, currentIndex + 1)
                    syncQueue()
                } finally {
                    djReordering = false
                }
            }
        }

        val finalNextIndex = djNextIndex(currentIndex, player.mediaItemCount)
        if (finalNextIndex < 0) {
            player.setDjPlan(null)
            return
        }
        val finalNextSong = songAtQueueIndex(finalNextIndex) ?: return
        val nextAnalysis = analyses[finalNextSong.id] ?: djEngine.analysisFor(finalNextSong.id)
        val plan = djEngine.buildPlan(
            fromIndex = currentIndex,
            incomingIndex = finalNextIndex,
            fromSong = currentSong,
            toSong = finalNextSong,
            a = currentAnalysis,
            b = nextAnalysis,
            settings = djSettings
        )
        player.setDjPlan(plan)
        updateDjStatus(currentAnalysis, nextAnalysis, plan)
        android.util.Log.i(
            "ParSoundDj",
            "Plan ${currentSong.title} -> ${finalNextSong.title}: " +
                "salida=${plan.outgoingStartMs}ms entrada=${plan.incomingStartMs}ms " +
                "fade=${plan.fadeMs}ms tempo=${"%.4f".format(plan.incomingSpeed)} " +
                "eq=${"%.2f".format(plan.eqDepth)} efecto=${plan.effect} score=${"%.2f".format(plan.score)}"
        )
    }

    private fun updateDjStatus(
        current: com.andrespar2.parsound.data.local.SongAnalysisEntity?,
        next: com.andrespar2.parsound.data.local.SongAnalysisEntity?,
        plan: DjTransitionPlan?
    ) {
        if (current == null || current.validBpm <= 0f) {
            _djStatus.value = "Analizando pista…"
            return
        }
        val partA = "${"%.0f".format(current.validBpm)} BPM · ${current.camelot} · E ${(current.energy * 100).toInt()}%"
        val partB = if (next != null && next.validBpm > 0f) {
            " → ${"%.0f".format(next.validBpm)} BPM · ${next.camelot}"
        } else ""
        val mix = if (plan != null) " · mezcla ${(plan.score * 100).toInt()}%" else ""
        _djStatus.value = partA + partB + mix
    }

    private fun songForQueueChange() {
        if (!djSettings.enabled) return
        djLastOptimizedSongId = -1L
        scheduleDjRefresh(reorder = true)
    }

    fun setQueue(
        songs: List<SongEntity>,
        startIndex: Int = 0,
        autoPlay: Boolean = true,
        shuffleOrder: Boolean = true
    ) {
        if (songs.isEmpty()) return
        _error.value = null
        songsById = songs.associateBy { it.id }
        val index = startIndex.coerceIn(songs.indices)
        val useShuffle = shuffleOrder && shufflePreference
        val orderedSongs = if (useShuffle && songs.size > 1) {
            listOf(songs[index]) + songs.filterIndexed { itemIndex, _ -> itemIndex != index }.shuffled()
        } else {
            songs
        }
        val orderedIndex = if (useShuffle && songs.size > 1) 0 else index
        val items = orderedSongs.map { it.toMediaItem() }
        val currentId = player.currentMediaItem?.mediaId
        val canCrossfade = autoPlay &&
            crossfadeValue > 0 &&
            player.isPlaying &&
            currentId != null &&
            currentId != items[orderedIndex].mediaId
        if (canCrossfade &&
            player.crossfadeToMediaItems(items, orderedIndex, crossfadeValue)
        ) {
            _queue.value = orderedSongs
            ensureService()
            syncFromPlayer()
            persistSessionAsync()
            songForQueueChange()
            return
        }
        _queue.value = orderedSongs
        player.setMediaItems(items, orderedIndex, 0L)
        player.setShuffleStatePreservingOrder(shufflePreference)
        if (autoPlay) {
            ensureService()
            player.play()
        } else {
            player.pause()
        }
        syncFromPlayer()
        persistSessionAsync()
        songForQueueChange()
    }

    fun playSong(song: SongEntity, list: List<SongEntity>) {
        if (list.isEmpty()) return
        _error.value = null
        val index = list.indexOfFirst { it.id == song.id }
            .takeIf { it >= 0 } ?: 0
        setQueue(list, index, autoPlay = true)
    }

    /** Reproduce toda una lista. Con aleatorio activo, la primera pista tambien es aleatoria. */
    fun playAll(list: List<SongEntity>) {
        if (list.isEmpty()) return
        val startIndex = if (shufflePreference && list.size > 1) {
            val currentId = _currentSong.value?.id
            val candidates = list.indices.filter { list[it].id != currentId }
            val pool = if (candidates.isNotEmpty()) candidates else list.indices.toList()
            pool.random()
        } else {
            0
        }
        setQueue(list, startIndex, autoPlay = true)
    }

    /** Activa el aleatorio (si hace falta) y empieza por una cancion aleatoria. */
    fun shuffleAll(list: List<SongEntity>) {
        if (list.isEmpty()) return
        if (!shufflePreference) setShufflePreference(true)
        playAll(list)
    }

    private fun setShufflePreference(enabled: Boolean) {
        shufflePreference = enabled
        if (player.shuffleModeEnabled != enabled) player.shuffleModeEnabled = enabled
        _shuffle.value = enabled
        scope.launch { preferences.setShuffle(enabled) }
    }

    fun play() {
        if (player.mediaItemCount == 0) return
        _error.value = null
        ensureService()
        player.play()
    }

    fun dismissError() {
        _error.value = null
    }

    fun skipError() {
        _error.value = null
        next()
        if (player.mediaItemCount > 0) play()
    }

    fun pause() = player.pause()

    fun toggle() {
        if (player.isPlaying || player.playWhenReady) player.pause() else play()
    }

    fun next() {
        player.skipNextWithFade()
    }

    fun previous() {
        player.skipPreviousWithFade()
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs.coerceAtLeast(0L))
        _positionMs.value = positionMs.coerceAtLeast(0L)
    }
    fun seekToQueueIndex(index: Int) {
        if (index in 0 until player.mediaItemCount) {
            player.seekTo(index, 0L)
            player.play()
        }
    }

    fun addToQueue(song: SongEntity) {
        songsById = songsById + (song.id to song)
        player.addMediaItem(song.toMediaItem())
        _queue.value = _queue.value + song
        persistSessionAsync()
        scheduleDjRefresh(reorder = false)
    }

    fun playNext(song: SongEntity) {
        songsById = songsById + (song.id to song)
        val index = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        player.addMediaItem(index, song.toMediaItem())
        syncQueue()
        persistSessionAsync()
        scheduleDjRefresh(reorder = false)
    }

    fun moveQueueItem(from: Int, to: Int) {
        if (from in 0 until player.mediaItemCount && to in 0 until player.mediaItemCount) {
            player.moveMediaItem(from, to)
            syncQueue()
            persistSessionAsync()
            scheduleDjRefresh(reorder = false)
        }
    }

    fun removeQueueItem(index: Int) {
        if (index in 0 until player.mediaItemCount) {
            player.removeMediaItem(index)
            syncQueue()
            persistSessionAsync()
            scheduleDjRefresh(reorder = false)
        }
    }

    fun clearQueue() {
        clearingQueue = true
        player.pause()
        player.clearMediaItems()
        _queue.value = emptyList()
        _currentSong.value = null
        _positionMs.value = 0
        _durationMs.value = 0
        _palette.value = PaletteColors.Default
        lastWidgetSongId = -1L
        lastWidgetPlaying = null
        lastHistorySongId = -1L
        persistedQueue = emptyList()
        persistedIndex = 0
        djPlanJob?.cancel()
        djPlanJob = null
        djLastOptimizedSongId = -1L
        player.setDjPlan(null)
        djEffectPlayer.stop()
        _djStatus.value = null
        scope.launch {
            preferences.clearSession()
            clearingQueue = false
        }
        updateWidget(force = true)
    }

    fun toggleShuffle() {
        val enabled = !player.shuffleModeEnabled
        setShufflePreference(enabled)
    }

    fun cycleRepeat() {
        val next = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        player.repeatMode = next
        _repeatMode.value = next
        scope.launch { preferences.setRepeatMode(next) }
    }

    fun setSpeed(value: Float) {
        val speed = value.coerceIn(0.5f, 2f)
        player.playbackParameters = PlaybackParameters(speed, player.playbackParameters.pitch)
        scope.launch { preferences.setPlaybackSpeed(speed) }
    }

    fun setPitch(value: Float) {
        val pitch = value.coerceIn(0.5f, 2f)
        player.playbackParameters = PlaybackParameters(player.playbackParameters.speed, pitch)
        scope.launch { preferences.setPitch(pitch) }
    }

    fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, maxVolume)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0)
        _volumeLevel.value = clamped
    }

    fun setPauseOnDisconnect(enabled: Boolean) {
        player.setPauseOnDisconnect(enabled)
    }

    private fun updateVolume() {
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current != _volumeLevel.value) _volumeLevel.value = current
    }

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        val millis = minutes.coerceAtLeast(1) * 60_000L
        _sleepEndsAt.value = System.currentTimeMillis() + millis
        _sleepRemaining.value = millis
        sleepTimerJob = scope.launch {
            while (_sleepEndsAt.value > System.currentTimeMillis()) {
                _sleepRemaining.value = _sleepEndsAt.value - System.currentTimeMillis()
                delay(500)
            }
            player.pause()
            _sleepEndsAt.value = 0
            _sleepRemaining.value = 0
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepEndsAt.value = 0
        _sleepRemaining.value = 0
    }

    private fun updateSleepRemaining() {
        if (_sleepEndsAt.value > 0) {
            _sleepRemaining.value = (_sleepEndsAt.value - System.currentTimeMillis()).coerceAtLeast(0)
        }
    }

    suspend fun restoreSessionOnce() = restoreMutex.withLock {
        if (restoreAttempted) return
        if (player.mediaItemCount > 0 || _currentSong.value != null) {
            restoreAttempted = true
            return
        }
        if (!preferences.resumeSession.first()) {
            restoreAttempted = true
            return
        }
        val songs = repository.allSongsOnce()
        // La biblioteca puede tardar en cargar: se reintenta cuando llegue.
        if (songs.isEmpty()) return
        val saved = preferences.savedSession()
        val byUri = songs.associateBy { it.uri }
        val restored = saved.queue.mapNotNull { byUri[it] }
        if (restored.isNotEmpty()) {
            val index = saved.index.coerceIn(restored.indices)
            setQueue(restored, index, autoPlay = false, shuffleOrder = false)
        } else {
            val index = songs.indexOfFirst { it.uri == saved.lastSongUri }
            if (index < 0) {
                restoreAttempted = true
                return
            }
            setQueue(songs, index, autoPlay = false, shuffleOrder = false)
        }
        val position = saved.position
        if (position > 0) player.seekTo(position)
        _positionMs.value = position
        restoreAttempted = true
        persistSession(position)
    }

    /** Guarda cola, canción actual y posición. Seguro desde cualquier corrutina. */
    suspend fun persistSession(positionMs: Long = player.currentPosition) {
        if (clearingQueue) return
        val song = _currentSong.value
        val queueUris = buildList {
            for (i in 0 until player.mediaItemCount) {
                val uri = player.getMediaItemAt(i).localConfiguration?.uri?.toString()
                if (!uri.isNullOrBlank()) add(uri)
            }
        }
        if (song == null && queueUris.isEmpty()) return
        val index = if (player.mediaItemCount > 0) player.currentMediaItemIndex else 0
        if (queueUris != persistedQueue || index != persistedIndex) {
            persistedQueue = queueUris
            persistedIndex = index
            preferences.saveSessionQueue(queueUris, index, song?.uri ?: "")
        }
        preferences.saveSessionPosition(positionMs)
    }

    fun persistSessionAsync(positionMs: Long = player.currentPosition) {
        val position = positionMs.coerceAtLeast(0L)
        scope.launch { persistSession(position) }
    }

    private fun persistProgressIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastPersistAt < 10_000) return
        lastPersistAt = now
        if (_currentSong.value == null) return
        persistSessionAsync()
    }

    fun pauseAndPersist() {
        player.pause()
        persistSessionAsync()
    }

    private fun ensureService() {
        runCatching {
            context.startService(Intent(context, PlaybackService::class.java))
        }
        ensureController()
    }

    /**
     * MediaSessionService solo publica la notificación multimedia cuando hay un
     * MediaController conectado. La app controla el reproductor directamente, pero
     * mantiene esta conexión para que el sistema muestre los controles y mantenga
     * el servicio en primer plano.
     */
    private fun ensureController() {
        if (mediaController?.isConnected == true || mediaControllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        mediaControllerFuture = future
        future.addListener({
            runCatching {
                mediaController = future.get()
            }.onFailure {
                mediaControllerFuture = null
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun refreshCurrentSong() {
        val id = _currentSong.value?.id ?: return
        scope.launch {
            repository.songById(id)?.let { refreshed ->
                songsById = songsById + (refreshed.id to refreshed)
                _currentSong.value = refreshed
                _queue.value = _queue.value.map { if (it.id == refreshed.id) refreshed else it }
            }
        }
    }

    private fun SongEntity.toMediaItem(): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setAlbumArtist(artist)
            .setTrackNumber(if (trackNumber > 0) trackNumber else null)
            .setGenre(genre)
            .setDurationMs(durationMs.takeIf { it > 0 })
            .setArtworkUri(artworkUri?.let { Uri.parse(it) })
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
        return MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun darken(color: Int, factor: Float): Int {
        val r = ((color shr 16 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val g = ((color shr 8 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val b = ((color and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun blend(color: Int, other: Int, ratio: Float): Int {
        val r = ((color shr 16 and 0xFF) * (1 - ratio) + (other shr 16 and 0xFF) * ratio).roundToInt()
        val g = ((color shr 8 and 0xFF) * (1 - ratio) + (other shr 8 and 0xFF) * ratio).roundToInt()
        val b = ((color and 0xFF) * (1 - ratio) + (other and 0xFF) * ratio).roundToInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun audioSessionId(): Int = player.currentAudioSessionId()
}

private const val MAX_DJ_CANDIDATES = 3
