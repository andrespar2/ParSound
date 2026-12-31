package com.andrespar2.parsound.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.andrespar2.parsound.MainActivity
import com.andrespar2.parsound.R
import com.andrespar2.parsound.player.PlayerManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Inject
    lateinit var manager: PlayerManager

    override fun onCreate() {
        super.onCreate()
        mediaSession = MediaSession.Builder(this, manager.player)
            .setSessionActivity(sessionActivityIntent())
            .build()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelName(R.string.notification_channel_name)
                .build()
        )
        scope.launch {
            manager.restoreSessionOnce()
            manager.updateWidget()
        }
    }

    private fun sessionActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // Android 8+ arranca este servicio en primer plano desde el PendingIntent
        // de los botones multimedia y del widget. Hay que llamar a startForeground
        // en menos de 5 s o el sistema mata la app por ANR.
        if (action == Intent.ACTION_MEDIA_BUTTON) {
            ensureForegroundPlaceholder()
            val event = mediaKeyEvent(intent)
            if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                scope.launch {
                    if (manager.player.mediaItemCount == 0) manager.restoreSessionOnce()
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_NEXT -> skipNext()
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipPrevious()
                        KeyEvent.KEYCODE_MEDIA_PLAY -> manager.play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> manager.pause()
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_HEADSETHOOK -> {
                            if (manager.player.mediaItemCount > 0) manager.toggle()
                        }
                    }
                    manager.updateWidget(true)
                }
            }
            return START_STICKY
        }
        if (action != null && action in COMMANDS) {
            ensureForegroundPlaceholder()
            scope.launch {
                if (manager.player.mediaItemCount == 0) {
                    manager.restoreSessionOnce()
                }
                when (action) {
                    ACTION_TOGGLE -> {
                        if (manager.player.mediaItemCount > 0) manager.toggle()
                    }
                    ACTION_NEXT -> skipNext()
                    ACTION_PREVIOUS -> skipPrevious()
                    ACTION_PLAY -> manager.play()
                    ACTION_PAUSE -> manager.pause()
                }
                manager.updateWidget(true)
            }
            return START_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun skipNext() {
        if (manager.player.mediaItemCount > 0) {
            manager.next()
            if (!manager.player.playWhenReady) manager.play()
        }
    }

    private fun skipPrevious() {
        if (manager.player.mediaItemCount > 0) {
            manager.previous()
            if (!manager.player.playWhenReady) manager.play()
        }
    }

    @Suppress("DEPRECATION")
    private fun mediaKeyEvent(intent: Intent): KeyEvent? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? KeyEvent
            }
        }.getOrNull()

    /**
     * Publica una notificacion provisional con el mismo id y canal que usa
     * Media3, de modo que su notificacion multimedia real la sustituye sin
     * duplicarla. Solo se invoca cuando el servicio llega por primer plano.
     */
    private fun ensureForegroundPlaceholder() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            val channelId = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (manager.getNotificationChannel(channelId) == null) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            channelId,
                            getString(R.string.notification_channel_name),
                            NotificationManager.IMPORTANCE_LOW
                        )
                    )
                }
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notification = builder
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("ParSound")
                .setContentText(getString(R.string.notification_channel_name))
                .setContentIntent(sessionActivityIntent())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build()
            startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification)
        }.onFailure {
            Log.w("ParSoundService", "No se pudo iniciar la notificacion en primer plano", it)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        scope.launch {
            manager.persistSession()
            if (!manager.player.isPlaying) stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_TOGGLE = "com.andrespar2.parsound.action.TOGGLE"
        const val ACTION_NEXT = "com.andrespar2.parsound.action.NEXT"
        const val ACTION_PREVIOUS = "com.andrespar2.parsound.action.PREVIOUS"
        const val ACTION_PLAY = "com.andrespar2.parsound.action.PLAY"
        const val ACTION_PAUSE = "com.andrespar2.parsound.action.PAUSE"

        private val COMMANDS = setOf(ACTION_TOGGLE, ACTION_NEXT, ACTION_PREVIOUS, ACTION_PLAY, ACTION_PAUSE)
    }
}
