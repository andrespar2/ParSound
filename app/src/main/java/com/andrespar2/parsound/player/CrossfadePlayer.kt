package com.andrespar2.parsound.player

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.SimpleBasePlayer.MediaItemData
import androidx.media3.common.SimpleBasePlayer.State
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.andrespar2.parsound.player.dj.DjEffectType
import com.andrespar2.parsound.player.dj.DjTransitionPlan
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.cos
import kotlin.math.sin

/**
 * Reproductor con dos motores ExoPlayer. El motor activo reproduce la pista actual
 * mientras el segundo prepara la siguiente para poder solapar audio de verdad
 * (crossfade) sin cortes ni duplicaciones.
 */
@UnstableApi
class CrossfadePlayer(context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val engines = arrayOf(createEngine(), createEngine())

    private var activeEngine = 0
    private var incomingEngine = -1

    /**
     * SimpleBasePlayer exige que cada elemento de la lista tenga un UID único.
     * No sirve el mediaId: una misma canción puede estar repetida en la cola.
     */
    private data class PlaylistEntry(val mediaItem: MediaItem, val uid: String)

    private var nextEntryId = 0L
    private var items: List<PlaylistEntry> = emptyList()
    private var itemData: List<MediaItemData> = emptyList()
    private var currentIndex = 0
    private var playWhenReadyState = false
    private var repeatModeState = Player.REPEAT_MODE_OFF
    private var shuffleState = false
    private var playbackParametersState = PlaybackParameters.DEFAULT
    private var volumeState = 1f
    private var crossfadeMs = 0
    private var crossfading = false
    private var prepared = false
    private var released = false
    private var lastError: PlaybackException? = null
    private var fadeRunnable: Runnable? = null
    private var fadeStartTime = 0L
    private var fadeDurationMs = 0L
    private var fadeOutIndex = 0
    private var fadeInIndex = -1
    private var preShuffleItems: List<PlaylistEntry>? = null
    private var pendingCrossfadeIndex = -1
    private var latestAudioSessionId = 0
    private var audioSessionListener: ((Int) -> Unit)? = null
    private var stateListener: (() -> Unit)? = null
    private var playlistSwapPending = false
    private var swapPreviousItems: List<PlaylistEntry> = emptyList()
    private var swapPreviousIndex = 0
    private var djMode = false
    private var djPlan: DjTransitionPlan? = null
    private var activeDjPlan: DjTransitionPlan? = null
    private var pendingFadeMs = 0
    private var pendingIncomingSpeed = 1f
    private var outEq: Equalizer? = null
    private var inEq: Equalizer? = null
    /** Efecto procedural sintetizado que se dispara al comenzar un fundido del DJ. */
    var onDjEffect: ((DjEffectType) -> Unit)? = null

    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        handler.post {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        playWhenReadyState = true
                        if (crossfading && fadeInIndex in engines.indices) {
                            engines[fadeInIndex].play()
                        } else {
                            currentEngine().play()
                        }
                        applyVolumes()
                    }
                    stateListener?.invoke()
                    invalidateState()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    resumeOnFocusGain = playWhenReadyState
                    hasAudioFocus = false
                    playWhenReadyState = false
                    engines.forEach { it.pause() }
                    stateListener?.invoke()
                    invalidateState()
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnFocusGain = false
                    hasAudioFocus = false
                    playWhenReadyState = false
                    engines.forEach { it.pause() }
                    stateListener?.invoke()
                    invalidateState()
                }
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (released) return
            if (playWhenReadyState && !crossfading) {
                maybeStartDjTransition()
                maybeStartCrossfade()
                invalidateState()
            }
            handler.postDelayed(this, 180L)
        }
    }

    private val engineListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val session = currentEngine().audioSessionId
            if (session != 0 && session != latestAudioSessionId) {
                latestAudioSessionId = session
                audioSessionListener?.invoke(session)
            }
            if (playbackState == Player.STATE_ENDED) {
                if (crossfading) return
                onTrackEnded()
            } else if (playbackState == Player.STATE_READY) {
                if (crossfading && fadeRunnable == null &&
                    incomingEngine in engines.indices &&
                    engines[incomingEngine].playbackState == Player.STATE_READY
                ) {
                    // El motor entrante ya está listo: se inicia el fundido.
                    startFadeAnimation()
                }
            }
            stateListener?.invoke()
            invalidateState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            stateListener?.invoke()
            invalidateState()
        }

        override fun onPlayerError(error: PlaybackException) {
            val incoming = engines.getOrNull(incomingEngine)
            if (crossfading && incoming != null && incoming.playerError != null) {
                debug("crossfade incoming error -> keep active")
                cancelCrossfadeKeepActive()
                stateListener?.invoke()
                invalidateState()
                return
            }
            lastError = error
            playWhenReadyState = false
            engines.forEach { it.pause() }
            abandonAudioFocus()
            stateListener?.invoke()
            invalidateState()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            playbackParametersState = playbackParameters
            invalidateState()
        }
    }

    init {
        engines.forEach { engine ->
            engine.addListener(engineListener)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                false
            )
            engine.setHandleAudioBecomingNoisy(true)
            engine.volume = 0f
        }
        engines[0].volume = volumeState
        handler.post(ticker)
    }

    fun setAudioSessionListener(listener: (Int) -> Unit) {
        audioSessionListener = listener
        val session = currentEngine().audioSessionId
        if (session != 0) listener(session)
    }

    fun setStateListener(listener: () -> Unit) {
        stateListener = listener
    }

    fun setCrossfadeMillis(value: Int) {
        crossfadeMs = value.coerceIn(0, 12_000)
    }

    fun crossfadeMillis(): Int = crossfadeMs

    fun setDjMode(enabled: Boolean) {
        djMode = enabled
        if (!enabled) djPlan = null
    }

    fun setDjPlan(plan: DjTransitionPlan?) {
        djPlan = plan
    }

    fun activeDjPlan(): DjTransitionPlan? = activeDjPlan

    fun isCrossfading(): Boolean = crossfading

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(audioFocusListener)
            .setWillPauseWhenDucked(true)
            .build()
            .also { focusRequest = it }
        val result = audioManager.requestAudioFocus(request)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        hasAudioFocus = false
        resumeOnFocusGain = false
    }

    fun setPauseOnDisconnect(enabled: Boolean) {
        engines.forEach { it.setHandleAudioBecomingNoisy(enabled) }
    }

    fun setDeviceVolume(value: Float) {
        volumeState = value.coerceIn(0f, 1f)
        applyVolumes()
        invalidateState()
    }

    fun currentAudioSessionId(): Int = currentEngine().audioSessionId

    fun currentEngineIsPlaying(): Boolean = currentEngine().isPlaying

    fun playNextWithFade(forceCrossfade: Boolean = false) {
        val next = nextIndex()
        if (next < 0) return
        goToIndex(next, 0, if (forceCrossfade) crossfadeMs else 0)
    }

    fun skipNextWithFade() {
        val next = nextIndex()
        debug("skipNext next=$next from=$currentIndex")
        if (next >= 0) {
            goToIndex(next, 0, crossfadeMs)
        }
    }

    fun skipPreviousWithFade() {
        if (items.isEmpty()) return
        if (currentEngine().currentPosition > 3_000) {
            currentEngine().seekTo(0)
            invalidateState()
            return
        }
        val previous = when {
            currentIndex > 0 -> currentIndex - 1
            repeatModeState == Player.REPEAT_MODE_ALL -> items.lastIndex
            else -> -1
        }
        debug("skipPrevious previous=$previous from=$currentIndex")
        if (previous >= 0) goToIndex(previous, 0, crossfadeMs)
        else currentEngine().seekTo(0)
    }

    /**
     * Cambia a una lista nueva mientras suena la pista actual, usando el
     * segundo motor para solapar la canción elegida con la anterior.
     */
    fun crossfadeToMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        fadeMillis: Int
    ): Boolean {
        if (released || mediaItems.isEmpty()) return false
        if (fadeMillis <= 0 || !playWhenReadyState || !currentEngine().isPlaying) return false
        val targetIndex = startIndex.coerceIn(mediaItems.indices)
        val currentId = items.getOrNull(currentIndex)?.mediaItem?.mediaId
        if (currentId != null && currentId == mediaItems[targetIndex].mediaId) return false
        if (crossfading) finishCrossfade()
        djPlan = null
        activeDjPlan = null
        pendingIncomingSpeed = 1f
        pendingFadeMs = crossfadeMs
        swapPreviousItems = items
        swapPreviousIndex = currentIndex
        items = mediaItems.map { entry(it) }
        itemData = buildItemData(items)
        currentIndex = targetIndex
        pendingCrossfadeIndex = targetIndex
        playlistSwapPending = true
        debug("queue crossfade target=$targetIndex tracks=${mediaItems.size} fade=$fadeMillis")
        beginCrossfade(targetIndex)
        invalidateState()
        return true
    }

    fun restartCurrentWithFade() {
        goToIndex(currentIndex, 0, crossfadeMs)
    }

    private fun createEngine(): ExoPlayer =
        ExoPlayer.Builder(appContext).setWakeMode(C.WAKE_MODE_LOCAL).build()

    private fun currentEngine(): ExoPlayer = engines[activeEngine]

    private fun applyVolumes() {
        if (crossfading) return
        engines.forEachIndexed { index, engine ->
            engine.volume = if (index == activeEngine) volumeState else 0f
        }
    }

    private fun entry(item: MediaItem): PlaylistEntry =
        PlaylistEntry(item, "ps-entry-${nextEntryId++}")

    private fun entries(list: List<MediaItem>): List<PlaylistEntry> = list.map { entry(it) }

    private fun buildItemData(list: List<PlaylistEntry>): List<MediaItemData> =
        list.map { entry ->
            val item = entry.mediaItem
            val durationMs = item.mediaMetadata.durationMs ?: 0L
            MediaItemData.Builder(entry.uid)
                .setMediaItem(item)
                .setMediaMetadata(item.mediaMetadata)
                .setDurationUs(if (durationMs > 0) durationMs * 1000 else 0L)
                .setIsSeekable(true)
                .setIsDynamic(false)
                .setDefaultPositionUs(0)
                .setPositionInFirstPeriodUs(0)
                .build()
        }

    override fun getState(): State {
        val engine = if (crossfading && incomingEngine in engines.indices) {
            engines[incomingEngine]
        } else {
            currentEngine()
        }
        val playbackState = when {
            items.isEmpty() -> Player.STATE_IDLE
            released -> Player.STATE_IDLE
            engine.playbackState == Player.STATE_IDLE && playWhenReadyState -> Player.STATE_BUFFERING
            else -> engine.playbackState
        }
        val builder = State.Builder()
            .setAvailableCommands(AVAILABLE_COMMANDS)
            .setPlayWhenReady(playWhenReadyState, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlayerError(lastError ?: engine.playerError)
            .setRepeatMode(repeatModeState)
            .setShuffleModeEnabled(shuffleState)
            .setIsLoading(engine.isLoading)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .setMaxSeekToPreviousPositionMs(3_000)
            .setPlaybackParameters(playbackParametersState)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setVolume(volumeState)
            .setPlaylist(itemData)
            .setCurrentMediaItemIndex(currentIndex.coerceAtLeast(0))
            .setContentPositionMs { engine.currentPosition.coerceAtLeast(0L) }
            .setContentBufferedPositionMs { engine.bufferedPosition.coerceAtLeast(0L) }
            .setTotalBufferedDurationMs { engine.totalBufferedDuration.coerceAtLeast(0L) }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (released) return Futures.immediateVoidFuture()
        if (crossfading && !playWhenReady) finishCrossfade()
        if (playWhenReady && !requestAudioFocus()) {
            playWhenReadyState = false
            stateListener?.invoke()
            invalidateState()
            return Futures.immediateVoidFuture()
        }
        playWhenReadyState = playWhenReady
        if (playWhenReady) {
            resumeOnFocusGain = false
            if (items.isEmpty()) {
                playWhenReadyState = false
                abandonAudioFocus()
                return Futures.immediateVoidFuture()
            }
            lastError = null
            if (!prepared) prepareActive()
            if (currentEngine().playbackState == Player.STATE_ENDED) {
                restartCurrent()
            }
            currentEngine().play()
            startTicker()
        } else {
            engines.forEach { it.pause() }
            abandonAudioFocus()
            persistPosition()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isNotEmpty() && !prepared) prepareActive()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playWhenReadyState = false
        crossfading = false
        incomingEngine = -1
        playlistSwapPending = false
        cancelFadeCallbacks()
        releaseDjEq()
        activeDjPlan = null
        pendingIncomingSpeed = 1f
        pendingFadeMs = crossfadeMs
        engines.forEach {
            it.pause()
            it.volume = 0f
        }
        currentEngine().volume = volumeState
        prepared = false
        abandonAudioFocus()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        handler.removeCallbacks(ticker)
        cancelFadeCallbacks()
        releaseDjEq()
        abandonAudioFocus()
        engines.forEach {
            runCatching { it.release() }
        }
        stateListener?.invoke()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        repeatModeState = repeatMode
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        if (shuffleState == shuffleModeEnabled) return Futures.immediateVoidFuture()
        val currentItem = items.getOrNull(currentIndex)
        if (shuffleModeEnabled) {
            preShuffleItems = items
            val rest = items.filterIndexed { index, _ -> index != currentIndex }.shuffled()
            items = listOfNotNull(currentItem) + rest
            currentIndex = 0
        } else {
            val base = preShuffleItems
            val currentUid = currentItem?.uid
            val restoredIndex = base?.indexOfFirst { it.uid == currentUid } ?: -1
            if (base != null && base.size == items.size && restoredIndex >= 0) {
                items = base
                currentIndex = restoredIndex
            }
        }
        itemData = buildItemData(items)
        shuffleState = shuffleModeEnabled
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    /**
     * Sincroniza el estado de aleatorio sin reordenar la lista actual.
     * PlayerManager ya entrega la cola en el orden definitivo al cambiar de
     * cancion; reordenar aqui con un snapshot antiguo hacia sonar otra pista.
     */
    fun setShuffleStatePreservingOrder(enabled: Boolean) {
        preShuffleItems = null
        if (shuffleState != enabled) {
            shuffleState = enabled
            invalidateState()
        }
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        playbackParametersState = playbackParameters
        engines.forEach { it.playbackParameters = playbackParameters }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        volumeState = volume.coerceIn(0f, 1f)
        applyVolumes()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<*> {
        cancelFadeCallbacks()
        releaseDjEq()
        crossfading = false
        incomingEngine = -1
        preShuffleItems = null
        playlistSwapPending = false
        djPlan = null
        activeDjPlan = null
        pendingIncomingSpeed = 1f
        pendingFadeMs = crossfadeMs
        items = entries(mediaItems)
        itemData = buildItemData(items)
        currentIndex = if (items.isEmpty()) 0 else startIndex.coerceIn(items.indices)
        lastError = null
        prepared = false
        engines.forEach { it.pause() }
        if (items.isEmpty()) {
            playWhenReadyState = false
            invalidateState()
            return Futures.immediateVoidFuture()
        }
        prepareActive(startPositionMs)
        invalidateState()
        if (playWhenReadyState) {
            currentEngine().play()
            startTicker()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        if (mediaItems.isEmpty()) return Futures.immediateVoidFuture()
        val wasEmpty = items.isEmpty()
        val insertAt = index.coerceIn(0, items.size)
        items = items.toMutableList().apply { addAll(insertAt, entries(mediaItems)) }
        currentIndex = when {
            wasEmpty -> 0
            insertAt <= currentIndex -> currentIndex + mediaItems.size
            else -> currentIndex
        }.coerceIn(0, items.lastIndex)
        itemData = buildItemData(items)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        val currentUid = items.getOrNull(currentIndex)?.uid
        val mutable = items.toMutableList()
        val moved = mutable.subList(fromIndex, toIndex).toList()
        repeat(toIndex - fromIndex) { mutable.removeAt(fromIndex) }
        mutable.addAll(newIndex.coerceIn(0, mutable.size), moved)
        items = mutable
        currentIndex = items.indexOfFirst { it.uid == currentUid }.coerceAtLeast(0)
        itemData = buildItemData(items)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        val removingCurrent = currentIndex in fromIndex until toIndex
        val currentUid = items.getOrNull(currentIndex)?.uid
        items = items.toMutableList().apply { subList(fromIndex, toIndex).clear() }
        itemData = buildItemData(items)
        if (items.isEmpty()) {
            playWhenReadyState = false
            engines.forEach { it.pause() }
            currentIndex = 0
        } else if (removingCurrent) {
            currentIndex = fromIndex.coerceIn(0, items.lastIndex)
            prepareActive()
            if (playWhenReadyState) currentEngine().play()
        } else {
            currentIndex = items.indexOfFirst { it.uid == currentUid }.coerceAtLeast(0)
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>
    ): ListenableFuture<*> {
        val currentUid = items.getOrNull(currentIndex)?.uid
        val mutable = items.toMutableList()
        mutable.subList(fromIndex, toIndex).clear()
        mutable.addAll(fromIndex, entries(mediaItems))
        items = mutable
        itemData = buildItemData(items)
        currentIndex = items.indexOfFirst { it.uid == currentUid }.coerceAtLeast(0)
        if (items.isEmpty()) playWhenReadyState = false
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        if (crossfading) finishCrossfade()
        val target = mediaItemIndex.coerceIn(items.indices)
        lastError = null
        if (target != currentIndex) {
            val fade = if (playWhenReadyState && crossfadeMs > 0) crossfadeMs else 0
            goToIndex(target, positionMs, fade)
        } else {
            currentEngine().seekTo(positionMs.coerceAtLeast(0))
            if (!prepared) prepareActive(positionMs)
            invalidateState()
        }
        return Futures.immediateVoidFuture()
    }

    private fun prepareActive(startPositionMs: Long = 0) {
        val item = items.getOrNull(currentIndex)?.mediaItem ?: return
        val engine = currentEngine()
        engine.setMediaItem(item, startPositionMs.coerceAtLeast(0))
        engine.playbackParameters = playbackParametersState
        engine.volume = volumeState
        engine.prepare()
        prepared = true
    }

    private fun startTicker() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun restartCurrent() {
        if (items.isEmpty()) return
        cancelCrossfadeKeepActive()
        currentEngine().seekTo(0)
        if (!prepared) prepareActive()
        currentEngine().play()
        playWhenReadyState = true
        invalidateState()
    }

    private fun maybeStartCrossfade() {
        if (djMode) return
        if (crossfadeMs <= 0 || crossfading || items.isEmpty() || !prepared) return
        val engine = currentEngine()
        if (engine.playbackState != Player.STATE_READY) return
        val duration = engine.duration
        if (duration <= 0 || duration == C.TIME_UNSET) return
        if (duration < crossfadeMs + 3_000L) return
        val remaining = duration - engine.currentPosition
        if (remaining > crossfadeMs || remaining <= 0) return
        val next = nextIndex()
        if (next < 0) return
        beginCrossfade(next)
    }

    /** Arranca la transicion inteligente cuando el motor actual llega al punto de salida. */
    private fun maybeStartDjTransition() {
        if (!djMode) return
        val plan = djPlan ?: return
        if (crossfading || items.isEmpty() || !prepared) return
        if (currentIndex != plan.fromIndex) return
        val current = items.getOrNull(currentIndex)?.mediaItem ?: return
        if (current.mediaId != plan.fromMediaId) return
        val engine = currentEngine()
        if (engine.playbackState != Player.STATE_READY) return
        if (engine.currentPosition < plan.outgoingStartMs) return
        val next = nextIndex()
        if (next != plan.incomingIndex) return
        val target = items.getOrNull(next)?.mediaItem ?: return
        if (target.mediaId != plan.toMediaId) return
        android.util.Log.i(
            "ParSoundDj",
            "Transicion -> ${plan.toMediaId} inicio=${plan.incomingStartMs}ms " +
                "fade=${plan.fadeMs}ms tempo=${"%.4f".format(plan.incomingSpeed)} " +
                "eq=${plan.eqDepth} efecto=${plan.effect} score=${"%.2f".format(plan.score)}"
        )
        beginCrossfade(
            targetIndex = next,
            startPositionMs = plan.incomingStartMs,
            speedMultiplier = plan.incomingSpeed,
            fadeMs = plan.fadeMs,
            plan = plan
        )
    }

    private fun nextIndex(): Int {
        if (items.isEmpty()) return -1
        if (repeatModeState == Player.REPEAT_MODE_ONE) return currentIndex
        if (currentIndex + 1 < items.size) return currentIndex + 1
        if (repeatModeState == Player.REPEAT_MODE_ALL) return 0
        return -1
    }

    private fun beginCrossfade(
        targetIndex: Int,
        startPositionMs: Long = 0L,
        speedMultiplier: Float = 1f,
        fadeMs: Int = crossfadeMs,
        plan: DjTransitionPlan? = null
    ) {
        if (crossfading || targetIndex !in items.indices) return
        debug("begin target=$targetIndex from=$currentIndex fade=$fadeMs")
        val target = items[targetIndex].mediaItem
        val engine = engines[1 - activeEngine]
        pendingCrossfadeIndex = targetIndex
        incomingEngine = 1 - activeEngine
        crossfading = true
        activeDjPlan = plan
        pendingFadeMs = fadeMs.coerceAtLeast(400)
        pendingIncomingSpeed = speedMultiplier.coerceIn(0.9f, 1.1f)
        engine.setMediaItem(target, startPositionMs.coerceAtLeast(0L))
        engine.playbackParameters = PlaybackParameters(
            playbackParametersState.speed * pendingIncomingSpeed,
            playbackParametersState.pitch
        )
        engine.volume = 0f
        engine.prepare()
        engine.play()
        handler.postDelayed({
            if (crossfading && engine.playbackState == Player.STATE_READY && fadeRunnable == null) {
                startFadeAnimation()
            }
        }, 120)
        // Si el motor entrante no está listo en 4 s se cancela de forma segura.
        handler.postDelayed({
            if (crossfading && fadeRunnable == null && engine.playbackState != Player.STATE_READY) {
                cancelCrossfadeKeepActive()
            }
        }, 4_000)
    }

    private fun startFadeAnimation() {
        if (!crossfading || fadeRunnable != null) return
        val incomingIdx = incomingEngine
        if (incomingIdx < 0) return
        val incoming = engines[incomingIdx]
        if (incoming.playbackState != Player.STATE_READY) return
        currentIndex = pendingCrossfadeIndex.coerceIn(items.indices)
        fadeOutIndex = activeEngine
        fadeInIndex = incomingIdx
        fadeStartTime = SystemClock.elapsedRealtime()
        fadeDurationMs = pendingFadeMs.toLong().coerceAtLeast(400L)
        val plan = activeDjPlan
        val eqDepth = plan?.eqDepth ?: 0f
        if (plan != null && plan.effect != DjEffectType.NONE) {
            onDjEffect?.invoke(plan.effect)
        }
        if (eqDepth > 0f) attachDjEq()
        incoming.volume = 0f
        incoming.play()
        val step = object : Runnable {
            override fun run() {
                if (!crossfading || fadeInIndex < 0) return
                val elapsed = SystemClock.elapsedRealtime() - fadeStartTime
                val t = (elapsed.toFloat() / fadeDurationMs).coerceIn(0f, 1f)
                val old = engines[fadeOutIndex]
                val next = engines[fadeInIndex]
                val oldGain = cos(t * Math.PI / 2).toFloat()
                val newGain = sin(t * Math.PI / 2).toFloat()
                old.volume = (volumeState * oldGain).coerceIn(0f, 1f)
                next.volume = (volumeState * newGain).coerceIn(0f, 1f)
                if (eqDepth > 0f) applyDjEq(t, eqDepth)
                if (t < 1f) {
                    handler.postDelayed(this, 16L)
                } else {
                    fadeRunnable = null
                    finishCrossfade()
                }
            }
        }
        fadeRunnable = step
        handler.post(step)
        invalidateState()
    }

    private fun cancelFadeCallbacks() {
        fadeRunnable?.let { handler.removeCallbacks(it) }
        fadeRunnable = null
        fadeInIndex = -1
    }

    /**
     * Ecualizacion progresiva del DJ: el motor saliente pierde graves y el
     * entrante los recupera poco a poco (intercambio de graves) para evitar
     * que dos partes intensas se solapen sin control.
     */
    private fun attachDjEq() {
        releaseDjEq()
        runCatching {
            val outSession = engines[fadeOutIndex].audioSessionId
            val inSession = engines[fadeInIndex].audioSessionId
            if (outSession != 0 && outSession != inSession) {
                outEq = Equalizer(0, outSession).also { it.enabled = true }
            }
            if (inSession != 0) {
                inEq = Equalizer(0, inSession).also { it.enabled = true }
            }
        }.onFailure {
            android.util.Log.w("ParSoundDj", "EQ de transicion no disponible", it)
            releaseDjEq()
        }
    }

    private fun applyDjEq(t: Float, depth: Float) {
        val bassMax = 1100
        val highMax = 300
        val fadeOutBass = (bassMax * depth * t * t).toInt()
        val fadeOutHigh = (highMax * depth * t).toInt()
        setEqCut(outEq, fadeOutBass, fadeOutHigh)
        val incomingBass = (bassMax * depth * (1f - t).coerceAtLeast(0f)).toInt()
        val incomingHigh = (highMax * depth * (1f - t) * 0.4f).toInt()
        setEqCut(inEq, incomingBass, incomingHigh)
    }

    private fun setEqCut(eq: Equalizer?, bassCutMb: Int, highCutMb: Int) {
        val effect = eq ?: return
        runCatching {
            val count = effect.numberOfBands.toInt()
            val range = effect.bandLevelRange
            val min = range[0].toInt()
            val max = range[1].toInt()
            for (index in 0 until count) {
                val band = index.toShort()
                val freqHz = effect.getCenterFreq(band) / 1000
                val target = when {
                    freqHz < 250 -> -bassCutMb
                    freqHz > 4000 -> -highCutMb
                    else -> 0
                }
                effect.setBandLevel(band, target.coerceIn(min, max).toShort())
            }
        }
    }

    private fun releaseDjEq() {
        runCatching {
            outEq?.enabled = false
            outEq?.release()
        }
        runCatching {
            inEq?.enabled = false
            inEq?.release()
        }
        outEq = null
        inEq = null
    }

    private fun debug(message: String) {
        if (com.andrespar2.parsound.BuildConfig.DEBUG) {
            android.util.Log.i("ParSoundXFade", message)
        }
    }

    private fun finishCrossfade() {
        if (!crossfading) return
        debug("finish active=$incomingEngine index=$currentIndex")
        val incomingIdx = incomingEngine
        cancelFadeCallbacks()
        releaseDjEq()
        val old = engines[activeEngine]
        old.pause()
        old.volume = 0f
        if (incomingIdx in engines.indices) {
            activeEngine = incomingIdx
            // Se restaura la velocidad/tono del usuario tras la sincronizacion DJ.
            engines[activeEngine].playbackParameters = playbackParametersState
            engines[activeEngine].volume = volumeState
            if (playWhenReadyState) engines[activeEngine].play()
        }
        incomingEngine = -1
        crossfading = false
        playlistSwapPending = false
        activeDjPlan = null
        pendingIncomingSpeed = 1f
        pendingFadeMs = crossfadeMs
        prepared = true
        stateListener?.invoke()
        invalidateState()
    }

    private fun cancelCrossfadeKeepActive() {
        val incomingIdx = incomingEngine
        cancelFadeCallbacks()
        releaseDjEq()
        if (incomingIdx in engines.indices) {
            engines[incomingIdx].pause()
            engines[incomingIdx].volume = 0f
            engines[incomingIdx].playbackParameters = playbackParametersState
        }
        if (playlistSwapPending && swapPreviousItems.isNotEmpty()) {
            items = swapPreviousItems
            itemData = buildItemData(items)
            currentIndex = swapPreviousIndex.coerceIn(items.indices)
            playlistSwapPending = false
        }
        incomingEngine = -1
        crossfading = false
        activeDjPlan = null
        pendingIncomingSpeed = 1f
        pendingFadeMs = crossfadeMs
        currentEngine().playbackParameters = playbackParametersState
        currentEngine().volume = volumeState
        invalidateState()
    }

    private fun onTrackEnded() {
        if (!playWhenReadyState) {
            stateListener?.invoke()
            invalidateState()
            return
        }
        if (repeatModeState == Player.REPEAT_MODE_ONE) {
            goToIndex(currentIndex, 0, crossfadeMs)
            return
        }
        val next = nextIndex()
        if (next >= 0) {
            goToIndex(next, 0, crossfadeMs)
        } else {
            playWhenReadyState = false
            abandonAudioFocus()
            stateListener?.invoke()
            invalidateState()
        }
    }

    private fun goToIndex(index: Int, positionMs: Long, fadeMs: Int) {
        if (index !in items.indices) return
        if (fadeMs > 0 && playWhenReadyState && currentEngine().isPlaying) {
            finishCrossfade()
            pendingCrossfadeIndex = index
            currentIndex = index
            beginCrossfade(index, fadeMs = fadeMs)
            return
        }
        cancelCrossfadeKeepActive()
        cancelFadeCallbacks()
        val engine = currentEngine()
        engines.forEach { it.pause() }
        currentIndex = index
        engine.setMediaItem(items[index].mediaItem, positionMs.coerceAtLeast(0))
        engine.playbackParameters = playbackParametersState
        engine.volume = volumeState
        engine.prepare()
        prepared = true
        if (playWhenReadyState) engine.play()
        invalidateState()
    }

    private fun persistPosition() {
        stateListener?.invoke()
    }

    private val AVAILABLE_COMMANDS: Player.Commands
        get() = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_AUDIO_ATTRIBUTES,
                Player.COMMAND_GET_VOLUME,
                Player.COMMAND_SET_VOLUME,
                Player.COMMAND_RELEASE
            )
            .build()
}
