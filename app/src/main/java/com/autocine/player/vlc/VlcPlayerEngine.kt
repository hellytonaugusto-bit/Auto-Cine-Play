package com.autocine.player.vlc

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

@Immutable
enum class AspectRatioOption(val label: String) {
    FIT("Ajustar"),
    FILL("Preencher"),
    STRETCH("Esticar"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3");

    fun next(): AspectRatioOption {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }
}

@Stable
class VlcPlayerEngine(context: Context) {

    companion object {
        private const val FIXED_VLC_VOLUME = 100
        private const val TIME_EMIT_BUCKET_MS = 500L
        private const val VOUT_WATCHDOG_INITIAL_MS = 1_800L
        private const val VOUT_WATCHDOG_SURFACE_MS = 550L
        private const val CODEC_RELEASE_SETTLE_MS = 160L
        private const val MAX_VOUT_RECOVERY_ATTEMPTS = 2
    }

    private data class PendingPlayRequest(
        val uri: Uri,
        val startPositionMs: Long,
        val forceRestart: Boolean
    )

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var currentPfd: ParcelFileDescriptor? = null
    private var attachedLayout: VLCVideoLayout? = null
    private var pendingLayout: VLCVideoLayout? = null
    private var pendingPlayRequest: PendingPlayRequest? = null

    @Volatile
    private var isReleased: Boolean = false

    @Volatile
    private var activeVoutCount: Int = 0

    private var playGeneration: Long = 0L
    private var recoveryAttemptsForCurrentMedia: Int = 0
    private var voutWatchdogRunnable: Runnable? = null
    private var pendingRecoveryRunnable: Runnable? = null

    private var duckMultiplier: Float = 1f
    private var currentAspectRatio: AspectRatioOption = AspectRatioOption.FIT
    private var lastNotifiedTimeBucket: Long = -1L
    private var lastNotifiedDurationMs: Long = -1L

    @Volatile
    var currentMediaUri: Uri? = null
        private set

    @Volatile
    var lastKnownPositionMs: Long = 0L
        private set

    @Volatile
    private var pendingSeekPositionMs: Long = 0L

    var onTimeChanged: ((positionMs: Long, durationMs: Long) -> Unit)? = null
    var onPlayingChanged: ((isPlaying: Boolean) -> Unit)? = null
    var onTrackEnded: (() -> Unit)? = null

    init {
        initVlcAsync()
    }

    /**
     * Inicializa LibVLC e MediaPlayer em thread de background para evitar travar
     * o primeiro frame (cold start) em centrais multimídia 32-bit com CPU básica.
     */
    private fun initVlcAsync() {
        Thread({
            if (isReleased) return@Thread
            // Opções enxutas para hardware modesto (32-bit / pouca RAM):
            // cache de arquivo reduzido, aceleração por hardware com fallback SW rápido,
            // sem DSP de time-stretch (sempre 1x), sem legendas complexas/SPU nem filtros pesados.
            val options = arrayListOf(
                "--file-caching=350",
                "--network-caching=600",
                "--drop-late-frames",
                "--skip-frames",
                "--avcodec-fast",
                "--avcodec-skiploopfilter=2",
                "--avcodec-threads=2",
                "--avcodec-hw=any",
                "--no-audio-time-stretch",
                "--no-sub-autodetect-file",
                "--no-spu",
                "--no-video-title-show",
                "--deinterlace=0",
                "--no-stats",
                "--no-osd"
            )
            val createdVlc = runCatching { LibVLC(appContext, options) }.getOrNull() ?: return@Thread
            if (isReleased) {
                runCatching { createdVlc.release() }
                return@Thread
            }
            val createdPlayer = runCatching { MediaPlayer(createdVlc) }.getOrNull()
            if (createdPlayer == null || isReleased) {
                runCatching { createdPlayer?.release() }
                runCatching { createdVlc.release() }
                return@Thread
            }

            mainHandler.post {
                if (isReleased) {
                    runCatching { createdPlayer.release() }
                    runCatching { createdVlc.release() }
                    return@post
                }
                libVlc = createdVlc
                mediaPlayer = createdPlayer.apply {
                    volume = FIXED_VLC_VOLUME
                    setEventListener { event ->
                        when (event.type) {
                            MediaPlayer.Event.Playing -> {
                                val resumeMs = pendingSeekPositionMs
                                if (resumeMs > 1000L) {
                                    pendingSeekPositionMs = 0L
                                    val maxLen = length.takeIf { it > 0L } ?: Long.MAX_VALUE
                                    time = resumeMs.coerceIn(0L, maxLen)
                                }
                                applyEffectiveVolume()
                                mainHandler.post {
                                    applyAspectRatioInternal(currentAspectRatio)
                                    if (attachedLayout != null && activeVoutCount <= 0) {
                                        scheduleVoutWatchdog(VOUT_WATCHDOG_INITIAL_MS)
                                    }
                                }
                                onPlayingChanged?.invoke(true)
                            }
                            MediaPlayer.Event.Vout -> {
                                activeVoutCount = event.voutCount
                                if (event.voutCount > 0) {
                                    mainHandler.post {
                                        cancelVoutWatchdog()
                                        mediaPlayer?.updateVideoSurfaces()
                                        applyAspectRatioInternal(currentAspectRatio)
                                        // Garante sincronização no frame seguinte de layout da SurfaceView
                                        attachedLayout?.post {
                                            if (!isReleased && activeVoutCount > 0) {
                                                mediaPlayer?.updateVideoSurfaces()
                                                applyAspectRatioInternal(currentAspectRatio)
                                            }
                                        }
                                    }
                                }
                            }
                            MediaPlayer.Event.Paused -> {
                                val currentPos = time.coerceAtLeast(0L)
                                if (currentPos > 0L) lastKnownPositionMs = currentPos
                                mainHandler.post { cancelVoutWatchdog() }
                                onPlayingChanged?.invoke(false)
                            }
                            MediaPlayer.Event.Stopped -> {
                                val currentPos = time.coerceAtLeast(0L)
                                if (currentPos > 0L) lastKnownPositionMs = currentPos
                                activeVoutCount = 0
                                mainHandler.post { cancelVoutWatchdog() }
                                onPlayingChanged?.invoke(false)
                            }
                            MediaPlayer.Event.TimeChanged -> {
                                val pos = time.coerceAtLeast(0L)
                                val dur = length.coerceAtLeast(0L)
                                if (pos > 0L) lastKnownPositionMs = pos
                                val bucket = pos / TIME_EMIT_BUCKET_MS
                                if (bucket != lastNotifiedTimeBucket || dur != lastNotifiedDurationMs) {
                                    lastNotifiedTimeBucket = bucket
                                    lastNotifiedDurationMs = dur
                                    onTimeChanged?.invoke(pos, dur)
                                }
                            }
                            MediaPlayer.Event.EndReached -> {
                                activeVoutCount = 0
                                lastKnownPositionMs = 0L
                                pendingSeekPositionMs = 0L
                                lastNotifiedTimeBucket = -1L
                                mainHandler.post { cancelVoutWatchdog() }
                                onTrackEnded?.invoke()
                            }
                            MediaPlayer.Event.EncounteredError -> {
                                activeVoutCount = 0
                                val expectedGen = playGeneration
                                val uri = currentMediaUri
                                val resumePos = lastKnownPositionMs
                                mainHandler.post {
                                    cancelVoutWatchdog()
                                    if (!isReleased && expectedGen == playGeneration &&
                                        uri != null && attachedLayout != null &&
                                        recoveryAttemptsForCurrentMedia < MAX_VOUT_RECOVERY_ATTEMPTS
                                    ) {
                                        recoveryAttemptsForCurrentMedia = MAX_VOUT_RECOVERY_ATTEMPTS
                                        cancelPendingRecovery()
                                        val fallback = Runnable {
                                            pendingRecoveryRunnable = null
                                            if (!isReleased && expectedGen == playGeneration && attachedLayout != null) {
                                                openAndStartMedia(
                                                    uri = uri,
                                                    startPositionMs = resumePos,
                                                    allowHwDecoder = false
                                                )
                                            }
                                        }
                                        pendingRecoveryRunnable = fallback
                                        mainHandler.postDelayed(fallback, CODEC_RELEASE_SETTLE_MS)
                                    }
                                }
                            }
                        }
                    }
                }

                applyEffectiveVolume()

                // Aplica imediatamente qualquer superfície ou reprodução solicitada durante o carregamento assíncrono
                pendingLayout?.let { layout ->
                    attachVideoLayout(layout)
                }
                pendingPlayRequest?.let { req ->
                    pendingPlayRequest = null
                    playUri(req.uri, startPositionMs = req.startPositionMs, forceRestart = req.forceRestart)
                }
            }
        }, "AutoCine-VlcInit").apply {
            isDaemon = true
        }.start()
    }

    /**
     * Anexa a superfície de vídeo (Tela Cheia, Mini-Player ou PiP) sem interromper nem reiniciar o vídeo.
     */
    fun attachVideoLayout(layout: VLCVideoLayout) {
        pendingLayout = layout
        val player = mediaPlayer ?: return
        if (attachedLayout === layout) return
        if (attachedLayout != null) {
            player.detachViews()
        }
        attachedLayout = layout
        player.attachViews(layout, null, false, false)
        applyAspectRatioInternal(currentAspectRatio)
        layout.post {
            if (!isReleased && attachedLayout === layout) {
                mediaPlayer?.updateVideoSurfaces()
                applyAspectRatioInternal(currentAspectRatio)
                // Se o áudio já estava tocando antes da Surface ficar pronta e nenhum vout subiu,
                // dispara verificação rápida para recuperar o vídeo automaticamente sem precisar trocar de faixa.
                if (mediaPlayer?.hasMedia() == true && mediaPlayer?.isPlaying == true && activeVoutCount <= 0) {
                    scheduleVoutWatchdog(VOUT_WATCHDOG_SURFACE_MS)
                }
            }
        }
    }

    /**
     * Desanexa apenas a View visual ao trocar de tela ou ir para segundo plano, mantendo áudio e posição intactos.
     */
    fun detachVideoLayout(layout: VLCVideoLayout) {
        if (pendingLayout === layout) {
            pendingLayout = null
        }
        val player = mediaPlayer ?: return
        if (attachedLayout === layout) {
            cancelVoutWatchdog()
            val pos = player.time.coerceAtLeast(0L)
            if (pos > 0L) lastKnownPositionMs = pos
            player.detachViews()
            attachedLayout = null
        }
    }

    fun hasActiveMedia(): Boolean {
        return currentMediaUri != null && (mediaPlayer?.hasMedia() == true || pendingPlayRequest != null)
    }

    fun hasActiveMediaFor(uri: Uri): Boolean {
        return currentMediaUri == uri && (mediaPlayer?.hasMedia() == true || pendingPlayRequest?.uri == uri)
    }

    /**
     * Carrega e reproduz uma URI. Se a mesma mídia já estiver ativa e forceRestart == false,
     * nunca recarrega nem reinicia do 00:00 — apenas garante volume, proporção e continuidade.
     */
    fun playUri(uri: Uri, startPositionMs: Long = 0L, forceRestart: Boolean = false) {
        val vlc = libVlc
        val player = mediaPlayer
        if (vlc == null || player == null) {
            // LibVLC ainda está carregando em background: enfileira para tocar imediatamente ao ficar pronta
            currentMediaUri = uri
            pendingSeekPositionMs = startPositionMs.coerceAtLeast(0L)
            lastKnownPositionMs = startPositionMs.coerceAtLeast(0L)
            pendingPlayRequest = PendingPlayRequest(uri, startPositionMs, forceRestart)
            return
        }

        pendingPlayRequest = null

        if (!forceRestart && hasActiveMediaFor(uri)) {
            applyEffectiveVolume()
            mainHandler.post {
                mediaPlayer?.updateVideoSurfaces()
                applyAspectRatioInternal(currentAspectRatio)
            }
            if (!player.isPlaying) {
                player.play()
            }
            if (attachedLayout != null && activeVoutCount <= 0) {
                scheduleVoutWatchdog(VOUT_WATCHDOG_SURFACE_MS)
            }
            return
        }

        playGeneration++
        recoveryAttemptsForCurrentMedia = 0
        cancelPendingRecovery()
        cancelVoutWatchdog()

        openAndStartMedia(
            uri = uri,
            startPositionMs = startPositionMs,
            allowHwDecoder = true
        )
    }

    private fun openAndStartMedia(
        uri: Uri,
        startPositionMs: Long,
        allowHwDecoder: Boolean
    ) {
        val vlc = libVlc ?: return
        val player = mediaPlayer ?: return

        closeActiveDescriptor()

        val media = if (uri.scheme == "content") {
            val pfd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            currentPfd = pfd
            if (pfd != null) {
                Media(vlc, pfd.fileDescriptor)
            } else {
                Media(vlc, uri)
            }
        } else {
            Media(vlc, uri)
        }

        // Sempre interrompe a mídia anterior antes de atribuir a nova Media para evitar tela preta intermitente
        player.stop()
        activeVoutCount = 0

        // Ativa aceleração por hardware (HW) sem forçar, permitindo fallback automático para software (SW).
        // Na 2ª tentativa de recuperação de tela preta (allowHwDecoder = false), força decodificação SW limpa.
        if (allowHwDecoder) {
            media.setHWDecoderEnabled(true, false)
            media.addOption(":codec=mediacodec_ndk,mediacodec_jni,all")
        } else {
            media.setHWDecoderEnabled(false, false)
            media.addOption(":codec=avcodec,all")
        }

        currentMediaUri = uri
        pendingSeekPositionMs = startPositionMs.coerceAtLeast(0L)
        lastKnownPositionMs = startPositionMs.coerceAtLeast(0L)
        lastNotifiedTimeBucket = -1L

        player.media = media
        media.release()
        applyEffectiveVolume()
        player.play()
        if (startPositionMs > 1000L) {
            player.time = startPositionMs
        }
        mainHandler.post {
            mediaPlayer?.updateVideoSurfaces()
            applyAspectRatioInternal(currentAspectRatio)
            if (attachedLayout != null && activeVoutCount <= 0) {
                scheduleVoutWatchdog(VOUT_WATCHDOG_INITIAL_MS)
            }
        }
    }

    private fun scheduleVoutWatchdog(delayMs: Long) {
        if (isReleased || attachedLayout == null) return
        cancelVoutWatchdog()
        val expectedGen = playGeneration
        val runnable = Runnable {
            recoverMissingVideoOutput(expectedGen)
        }
        voutWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelVoutWatchdog() {
        voutWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        voutWatchdogRunnable = null
    }

    private fun cancelPendingRecovery() {
        pendingRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRecoveryRunnable = null
    }

    /**
     * Recuperação automática anti-tela-preta (equivalente automático a pular e voltar o vídeo):
     * Se o vídeo estiver tocando áudio com Surface anexada, mas activeVoutCount == 0:
     * - Tentativa 1: para o decoder, aguarda 160ms para liberar o MediaCodec único da central e reabre em HW na mesma posição.
     * - Tentativa 2: se ainda continuar sem saída de vídeo, reabre em modo Software (SW) na mesma posição.
     */
    private fun recoverMissingVideoOutput(expectedGen: Long) {
        voutWatchdogRunnable = null
        if (isReleased || expectedGen != playGeneration) return
        val player = mediaPlayer ?: return
        val uri = currentMediaUri ?: return
        if (attachedLayout == null || !player.hasMedia() || !player.isPlaying) return
        if (activeVoutCount > 0) return

        // Não tenta recuperar arquivos puramente de áudio (0 faixas de vídeo)
        val videoTracks = runCatching { player.videoTracksCount }.getOrDefault(-1)
        if (videoTracks == 0) return

        if (recoveryAttemptsForCurrentMedia >= MAX_VOUT_RECOVERY_ATTEMPTS) return
        recoveryAttemptsForCurrentMedia++
        val useHwDecoder = recoveryAttemptsForCurrentMedia == 1
        val resumePos = getPositionMs()

        // Libera completamente o slot de hardware MediaCodec antes de recriar a sessão de vídeo
        player.stop()
        activeVoutCount = 0

        cancelPendingRecovery()
        val recovery = Runnable {
            pendingRecoveryRunnable = null
            if (isReleased || expectedGen != playGeneration) return@Runnable
            if (attachedLayout == null) return@Runnable
            openAndStartMedia(
                uri = uri,
                startPositionMs = resumePos,
                allowHwDecoder = useHwDecoder
            )
        }
        pendingRecoveryRunnable = recovery
        mainHandler.postDelayed(recovery, CODEC_RELEASE_SETTLE_MS)
    }

    fun play() {
        applyEffectiveVolume()
        val player = mediaPlayer ?: return
        player.play()
        mainHandler.post {
            if (!isReleased && attachedLayout != null) {
                mediaPlayer?.updateVideoSurfaces()
                applyAspectRatioInternal(currentAspectRatio)
                if (activeVoutCount <= 0) {
                    scheduleVoutWatchdog(VOUT_WATCHDOG_SURFACE_MS)
                }
            }
        }
    }

    fun pause() {
        cancelVoutWatchdog()
        val pos = mediaPlayer?.time?.coerceAtLeast(0L) ?: 0L
        if (pos > 0L) lastKnownPositionMs = pos
        mediaPlayer?.pause()
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (player.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        val maxLen = player.length.takeIf { it > 0L } ?: Long.MAX_VALUE
        val clamped = positionMs.coerceIn(0L, maxLen)
        lastKnownPositionMs = clamped
        lastNotifiedTimeBucket = -1L
        player.time = clamped
        if (attachedLayout != null && player.isPlaying && activeVoutCount <= 0) {
            scheduleVoutWatchdog(VOUT_WATCHDOG_SURFACE_MS)
        }
    }

    /**
     * Chamado quando a Activity volta para primeiro plano (retorno da câmera de ré, tela apagada ou troca de app).
     */
    fun onActivityResumed() {
        mainHandler.post {
            if (isReleased) return@post
            mediaPlayer?.updateVideoSurfaces()
            applyAspectRatioInternal(currentAspectRatio)
            if (attachedLayout != null && mediaPlayer?.isPlaying == true && activeVoutCount <= 0) {
                scheduleVoutWatchdog(VOUT_WATCHDOG_SURFACE_MS)
            }
        }
    }

    fun getPositionMs(): Long {
        val live = mediaPlayer?.time ?: -1L
        return if (live > 0L) live else lastKnownPositionMs.coerceAtLeast(0L)
    }

    fun getDurationMs(): Long = mediaPlayer?.length?.coerceAtLeast(0L) ?: 0L

    // Volume interno da libVLC sempre travado em 100% para nunca criar volume separado do sistema da multimídia.
    // Apenas o ducking temporário de navegação GPS (AudioFocusController) reduz momentaneamente o ganho.
    fun setDucking(ducked: Boolean) {
        duckMultiplier = if (ducked) 0.25f else 1.0f
        applyEffectiveVolume()
    }

    private fun applyEffectiveVolume() {
        val effective = (FIXED_VLC_VOLUME * duckMultiplier).toInt().coerceIn(0, 100)
        mediaPlayer?.setVolume(effective)
    }

    fun applyAspectRatio(option: AspectRatioOption) {
        currentAspectRatio = option
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyAspectRatioInternal(option)
        } else {
            mainHandler.post { applyAspectRatioInternal(option) }
        }
    }

    fun reapplyAspectRatio() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyAspectRatioInternal(currentAspectRatio)
        } else {
            mainHandler.post { applyAspectRatioInternal(currentAspectRatio) }
        }
    }

    private fun applyAspectRatioInternal(option: AspectRatioOption) {
        val player = mediaPlayer ?: return
        // Sempre reseta scale e aspectRatio antes de aplicar o ScaleType nativo da libVLC
        player.scale = 0f
        player.aspectRatio = null
        when (option) {
            AspectRatioOption.FIT -> {
                player.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
            }
            AspectRatioOption.FILL -> {
                player.videoScale = MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            }
            AspectRatioOption.STRETCH -> {
                player.videoScale = MediaPlayer.ScaleType.SURFACE_FILL
            }
            AspectRatioOption.RATIO_16_9 -> {
                player.aspectRatio = "16:9"
                player.videoScale = MediaPlayer.ScaleType.SURFACE_16_9
            }
            AspectRatioOption.RATIO_4_3 -> {
                player.aspectRatio = "4:3"
                player.videoScale = MediaPlayer.ScaleType.SURFACE_4_3
            }
        }
    }

    private fun closeActiveDescriptor() {
        runCatching { currentPfd?.close() }
        currentPfd = null
    }

    fun release() {
        isReleased = true
        cancelVoutWatchdog()
        cancelPendingRecovery()
        activeVoutCount = 0
        pendingLayout = null
        pendingPlayRequest = null
        mediaPlayer?.stop()
        mediaPlayer?.detachViews()
        mediaPlayer?.release()
        libVlc?.release()
        closeActiveDescriptor()
        attachedLayout = null
        currentMediaUri = null
        mediaPlayer = null
        libVlc = null
    }
}
