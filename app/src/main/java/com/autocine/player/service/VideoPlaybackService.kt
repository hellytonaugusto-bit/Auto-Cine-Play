package com.autocine.player.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.autocine.player.MainActivity
import com.autocine.player.R
import com.autocine.player.audio.AudioFocusController
import com.autocine.player.data.PreferencesManager
import com.autocine.player.vlc.VlcPlayerEngine

class VideoPlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "videon_playback_channel"
        const val BOOT_CHANNEL_ID = "videon_boot_launch_channel"
        const val NOTIFICATION_ID = 1001
        const val BOOT_LAUNCH_NOTIFICATION_ID = 1002
        const val ACTION_PREV = "com.videon.player.ACTION_PREV"
        const val ACTION_TOGGLE = "com.videon.player.ACTION_TOGGLE"
        const val ACTION_NEXT = "com.videon.player.ACTION_NEXT"
        const val ACTION_BOOT_AUTO_LAUNCH = "com.videon.player.ACTION_BOOT_AUTO_LAUNCH"
        private const val EXTRA_BOOT_SOURCE = "boot_source"

        fun start(context: Context) {
            val intent = Intent(context, VideoPlaybackService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startForBootAutoLaunch(context: Context, sourceAction: String) {
            val intent = Intent(context, VideoPlaybackService::class.java).apply {
                action = ACTION_BOOT_AUTO_LAUNCH
                putExtra(EXTRA_BOOT_SOURCE, sourceAction)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): VideoPlaybackService = this@VideoPlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastAutoLaunchElapsedMs: Long = 0L

    lateinit var engine: VlcPlayerEngine
        private set
    lateinit var audioFocus: AudioFocusController
        private set

    private lateinit var mediaSession: MediaSessionCompat
    private var currentTitle: String = "VIDEON"
    private var isPlayingNow: Boolean = false

    var onExternalPrev: (() -> Unit)? = null
    var onExternalNext: (() -> Unit)? = null
    var onExternalToggle: (() -> Unit)? = null

    /**
     * Captura eventos de retorno do Sleep / ACC ON enquanto o serviço permanece vivo em segundo plano
     * (comum em centrais Essgoo CVD1810-WJ que não fazem Cold Boot após desligar a chave).
     */
    private val wakeAccReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val prefs = PreferencesManager(this@VideoPlaybackService)
            if (!prefs.isStartOnBootEnabledSync()) return
            scheduleAutoLaunchMainActivity(delayMs = 1500L, source = action)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        engine = VlcPlayerEngine(this)
        audioFocus = AudioFocusController(
            context = this,
            onPauseRequired = { engine.pause() },
            onResumeAllowed = { engine.play() },
            onDuckChanged = { ducked -> engine.setDucking(ducked) }
        )

        mediaSession = MediaSessionCompat(this, "VideonMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (audioFocus.requestFocus()) engine.play()
                }
                override fun onPause() = engine.pause()
                override fun onSkipToNext() { onExternalNext?.invoke() }
                override fun onSkipToPrevious() { onExternalPrev?.invoke() }
            })
            isActive = true
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        registerWakeAccReceiver()
    }

    private fun registerWakeAccReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction("autochips.intent.action.QB_POWERON")
            addAction("com.autochips.action.QB_POWERON")
            addAction("com.xyauto.broadcast.ACC_ON")
            addAction("com.atc.action.ACC_ON")
            addAction("android.intent.action.ACC_ON")
            addAction("com.car.acc.on")
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                wakeAccReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREV -> onExternalPrev?.invoke()
            ACTION_TOGGLE -> onExternalToggle?.invoke()
            ACTION_NEXT -> onExternalNext?.invoke()
            ACTION_BOOT_AUTO_LAUNCH -> {
                val src = intent.getStringExtra(EXTRA_BOOT_SOURCE).orEmpty()
                // Atraso de 3.5s para abrir depois que o CarLauncher da Essgoo terminar o boot e o USB montar
                scheduleAutoLaunchMainActivity(delayMs = 3500L, source = src)
            }
        }
        return START_STICKY
    }

    private fun scheduleAutoLaunchMainActivity(delayMs: Long, source: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoLaunchElapsedMs < 8_000L) return
        lastAutoLaunchElapsedMs = now

        mainHandler.postDelayed({
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
                putExtra("launched_from_boot", true)
                putExtra("boot_source", source)
            }

            val canOverlay = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)
            if (canOverlay || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                runCatching { startActivity(launchIntent) }
            } else {
                // Fallback para Android 10+ sem permissão de sobreposição: tenta abrir e envia Full-Screen Intent
                runCatching { startActivity(launchIntent) }
                postFullScreenAutoLaunchNotification(launchIntent)
            }
        }, delayMs)
    }

    private fun postFullScreenAutoLaunchNotification(launchIntent: Intent) {
        val pending = PendingIntent.getActivity(
            this,
            99,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, BOOT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("VIDEON pronto")
            .setContentText("Toque para abrir e retomar seu vídeo")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setFullScreenIntent(pending, true)
            .setContentIntent(pending)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(BOOT_LAUNCH_NOTIFICATION_ID, notif) }
    }

    fun updateNotification(title: String, playing: Boolean) {
        currentTitle = title
        isPlayingNow = playing
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(
                if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                engine.getPositionMs(),
                1f
            )
            .build()
        mediaSession.setPlaybackState(state)

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevPending = serviceActionIntent(ACTION_PREV, 1)
        val togglePending = serviceActionIntent(ACTION_TOGGLE, 2)
        val nextPending = serviceActionIntent(ACTION_NEXT, 3)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(currentTitle)
            .setContentText(if (isPlayingNow) "Reproduzindo em segundo plano" else "Pausado")
            .setContentIntent(openAppIntent)
            .setOngoing(isPlayingNow)
            .setSilent(true)
            .addAction(android.R.drawable.ic_media_previous, getString(R.string.pip_action_prev), prevPending)
            .addAction(
                if (isPlayingNow) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isPlayingNow) getString(R.string.pip_action_pause) else getString(R.string.pip_action_play),
                togglePending
            )
            .addAction(android.R.drawable.ic_media_next, getString(R.string.pip_action_next), nextPending)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun serviceActionIntent(action: String, code: Int): PendingIntent {
        val intent = Intent(this, VideoPlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            code,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val playbackChannel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            val bootChannel = NotificationChannel(
                BOOT_CHANNEL_ID,
                "Inicialização Automática VIDEON",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(playbackChannel)
            nm.createNotificationChannel(bootChannel)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(wakeAccReceiver) }
        audioFocus.abandonFocus()
        mediaSession.release()
        engine.release()
        super.onDestroy()
    }
}
