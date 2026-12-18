import { AndroidProjectFile } from './buildAndManifestFiles';

export const KOTLIN_CORE_FILES: AndroidProjectFile[] = [
  {
    path: 'app/src/main/java/com/autocine/player/vlc/VlcPlayerEngine.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Motor libVLC assíncrono otimizado para hardware 32-bit com HW+SW fallback, volume travado em 100%, proporção e fila contínua',
    content: `package com.autocine.player.vlc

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
                                mainHandler.post { applyAspectRatioInternal(currentAspectRatio) }
                                onPlayingChanged?.invoke(true)
                            }
                            MediaPlayer.Event.Vout -> {
                                if (event.voutCount > 0) {
                                    mainHandler.post {
                                        mediaPlayer?.updateVideoSurfaces()
                                        applyAspectRatioInternal(currentAspectRatio)
                                    }
                                }
                            }
                            MediaPlayer.Event.Paused,
                            MediaPlayer.Event.Stopped -> {
                                val currentPos = time.coerceAtLeast(0L)
                                if (currentPos > 0L) lastKnownPositionMs = currentPos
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
                                lastKnownPositionMs = 0L
                                pendingSeekPositionMs = 0L
                                lastNotifiedTimeBucket = -1L
                                onTrackEnded?.invoke()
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
            mainHandler.post { applyAspectRatioInternal(currentAspectRatio) }
            if (!player.isPlaying) {
                player.play()
            }
            return
        }

        closeActiveDescriptor()

        val media = if (uri.scheme == "content") {
            val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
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

        // Ativa aceleração por hardware (HW) sem forçar, permitindo fallback automático para software (SW)
        media.setHWDecoderEnabled(true, false)
        media.addOption(":codec=mediacodec_ndk,mediacodec_jni,all")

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
        mainHandler.post { applyAspectRatioInternal(currentAspectRatio) }
    }

    fun play() {
        applyEffectiveVolume()
        mediaPlayer?.play()
    }

    fun pause() {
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
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/audio/AudioFocusController.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Gerenciador de AudioFocusRequest: ducking em comandos do Waze/Maps e pausa apenas em foco exclusivo',
    content: `package com.autocine.player.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.annotation.RequiresApi

class AudioFocusController(
    context: Context,
    private val onPauseRequired: () -> Unit,
    private val onResumeAllowed: () -> Unit,
    private val onDuckChanged: (Boolean) -> Unit
) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var pausedByTransientLoss = false
    private var hasFocus = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                onDuckChanged(false)
                if (pausedByTransientLoss) {
                    pausedByTransientLoss = false
                    onResumeAllowed()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Outro app assumiu áudio exclusivo (Spotify, YouTube, Rádio, Ligação longa)
                hasFocus = false
                pausedByTransientLoss = false
                onDuckChanged(false)
                onPauseRequired()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Interrupção temporária (ex.: chamada curta ou assistente de voz)
                pausedByTransientLoss = true
                onDuckChanged(false)
                onPauseRequired()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Navegação GPS (Waze / Google Maps): apenas reduz volume sem pausar
                onDuckChanged(true)
            }
        }
    }

    private val focusRequestOreo: AudioFocusRequest? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createFocusRequestOreo()
        } else {
            null
        }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createFocusRequestOreo(): AudioFocusRequest {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        return AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
    }

    fun requestFocus(): Boolean {
        if (hasFocus) return true
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequestOreo ?: return false
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }

    fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequestOreo?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
        hasFocus = false
        pausedByTransientLoss = false
        onDuckChanged(false)
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/data/FolderIndexCache.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Cache persistente em disco (<50ms no cold start) para listas de pastas e vídeos do Pen Drive / SD / Interna',
    content: `package com.autocine.player.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Cache leve em disco (JSON) para snapshots de pastas já escaneadas.
 * Permite exibir instantaneamente (<50ms) a lista de vídeos do Pen Drive / SD / Interna
 * logo ao abrir o VIDEON, enquanto a verificação real roda silenciosamente em segundo plano.
 */
class FolderIndexCache(context: Context) {

    private val cacheDir: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        File(context.applicationContext.cacheDir, "videon_folder_idx").apply {
            if (!exists()) mkdirs()
        }
    }

    private fun fileForKey(key: String): File {
        val hash = key.hashCode().toUInt().toString(16)
        return File(cacheDir, "idx_$hash.json")
    }

    suspend fun readSnapshot(cacheKey: String): DirectorySnapshot? = withContext(Dispatchers.IO) {
        runCatching {
            val file = fileForKey(cacheKey)
            if (!file.exists() || !file.isFile) return@withContext null
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optString("k") != cacheKey) return@withContext null

            val subsArr = root.optJSONArray("s") ?: JSONArray()
            val subs = ArrayList<FolderEntry>(subsArr.length())
            for (i in 0 until subsArr.length()) {
                val obj = subsArr.getJSONObject(i)
                val pathArr = obj.optJSONArray("p") ?: JSONArray()
                val relPath = ArrayList<String>(pathArr.length())
                for (j in 0 until pathArr.length()) {
                    relPath.add(pathArr.getString(j))
                }
                subs.add(
                    FolderEntry(
                        id = obj.getString("id"),
                        name = obj.getString("n"),
                        relativePath = relPath,
                        sourceLabel = obj.optString("sl", ""),
                        depth = obj.optInt("d", relPath.size),
                        videoCount = obj.optInt("vc", -1),
                        documentId = obj.optString("doc", "")
                    )
                )
            }

            val vidsArr = root.optJSONArray("v") ?: JSONArray()
            val videos = ArrayList<VideoFileItem>(vidsArr.length())
            for (i in 0 until vidsArr.length()) {
                val obj = vidsArr.getJSONObject(i)
                videos.add(
                    VideoFileItem(
                        id = obj.getString("id"),
                        uri = Uri.parse(obj.getString("u")),
                        name = obj.getString("n"),
                        sizeBytes = obj.optLong("sz", 0L),
                        lastModified = obj.optLong("lm", 0L),
                        isSafDocument = obj.optBoolean("saf", false),
                        folderName = obj.optString("fn", ""),
                        folderId = obj.optString("fid", "")
                    )
                )
            }

            DirectorySnapshot(subfolders = subs, videos = videos)
        }.getOrNull()
    }

    suspend fun writeSnapshot(cacheKey: String, snapshot: DirectorySnapshot) = withContext(Dispatchers.IO) {
        runCatching {
            val root = JSONObject()
            root.put("k", cacheKey)

            val subsArr = JSONArray()
            snapshot.subfolders.forEach { sub ->
                val obj = JSONObject()
                obj.put("id", sub.id)
                obj.put("n", sub.name)
                val pathArr = JSONArray()
                sub.relativePath.forEach { pathArr.put(it) }
                obj.put("p", pathArr)
                obj.put("sl", sub.sourceLabel)
                obj.put("d", sub.depth)
                obj.put("vc", sub.videoCount)
                obj.put("doc", sub.documentId)
                subsArr.put(obj)
            }
            root.put("s", subsArr)

            val vidsArr = JSONArray()
            snapshot.videos.forEach { v ->
                val obj = JSONObject()
                obj.put("id", v.id)
                obj.put("u", v.uri.toString())
                obj.put("n", v.name)
                obj.put("sz", v.sizeBytes)
                obj.put("lm", v.lastModified)
                obj.put("saf", v.isSafDocument)
                obj.put("fn", v.folderName)
                obj.put("fid", v.folderId)
                vidsArr.put(obj)
            }
            root.put("v", vidsArr)

            val target = fileForKey(cacheKey)
            val tmp = File(cacheDir, "\${target.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    fun clearAll() {
        runCatching {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/data/StorageRepository.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Leitura rápida via File nativo / DocumentsContract com modelos @Immutable, cache memória+disco, busca pré-normalizada e exclusão',
    content: `package com.autocine.player.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

@Immutable
enum class SortOrder(val label: String) {
    NAME_ASC("Nome (A–Z)"),
    NAME_DESC("Nome (Z–A)"),
    DATE_DESC("Mais recentes");

    fun next(): SortOrder = entries[(ordinal + 1) % entries.size]
}

@Immutable
data class VideoFileItem(
    val id: String,
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val isSafDocument: Boolean,
    val folderName: String = "",
    val folderId: String = "",
    val normalizedName: String = StorageRepository.normalizeForSearch(name)
)

@Immutable
data class FolderEntry(
    val id: String,
    val name: String,
    val relativePath: List<String>,
    val sourceLabel: String,
    val depth: Int = 0,
    val videoCount: Int = -1,
    val documentId: String = "",
    val normalizedName: String = StorageRepository.normalizeForSearch(name)
)

@Immutable
data class DirectorySnapshot(
    val subfolders: List<FolderEntry>,
    val videos: List<VideoFileItem>
)

class StorageRepository(private val context: Context) {

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv",
            "webm", "ts", "mpg", "mpeg", "3gp", "m4v", "vob"
        )

        private val DIACRITICS_REGEX = Regex("\\\\p{InCombiningDiacriticalMarks}+")

        private val SAF_CHILD_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        /**
         * Normaliza texto removendo acentos e ignorando maiúsculas/minúsculas.
         * Ex.: "pagode e forró.mp4" -> "pagode e forro.mp4" (encontrado por "gode" ou "forro").
         */
        fun normalizeForSearch(input: String): String {
            val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
            return DIACRITICS_REGEX.replace(nfd, "").lowercase().trim()
        }

        fun filterBySubstring(items: List<VideoFileItem>, query: String): List<VideoFileItem> {
            val normalizedQuery = normalizeForSearch(query)
            if (normalizedQuery.isEmpty()) return items
            return items.filter { it.normalizedName.contains(normalizedQuery) }
        }

        fun sortItems(items: List<VideoFileItem>, sortOrder: SortOrder): List<VideoFileItem> =
            when (sortOrder) {
                SortOrder.NAME_ASC -> items.sortedBy { it.normalizedName }
                SortOrder.NAME_DESC -> items.sortedByDescending { it.normalizedName }
                SortOrder.DATE_DESC -> items.sortedByDescending { it.lastModified }
            }
    }

    // Cache em memória por pasta para navegação instantânea (0 ms) ao entrar/voltar.
    // Complementado por cache persistente em disco (<50 ms no cold start).
    // Só é limpo quando o usuário toca em "Atualizar" ou exclui um arquivo.
    private val diskIndexCache = FolderIndexCache(context)
    private val directoryCache = ConcurrentHashMap<String, DirectorySnapshot>()
    private val allFoldersCache = ConcurrentHashMap<String, List<VideoFileItem>>()
    private val safDocumentIdCache = ConcurrentHashMap<String, String>()

    private fun buildDirCacheKey(rootUriString: String, relativePath: List<String>): String =
        "$rootUriString::\${relativePath.joinToString("/")}"

    /**
     * Retorna instantaneamente o snapshot em cache (0 ms) sem bloquear ou acessar o Pen Drive.
     */
    fun getCachedDirectoryEntries(
        rootUriString: String,
        relativePath: List<String> = emptyList()
    ): DirectorySnapshot? {
        if (rootUriString.isEmpty()) return null
        return directoryCache[buildDirCacheKey(rootUriString, relativePath)]
    }

    /**
     * Tenta carregar em <50ms o último índice salvo em disco para exibição imediata no cold start.
     */
    suspend fun readDiskCachedDirectoryEntries(
        rootUriString: String,
        relativePath: List<String> = emptyList()
    ): DirectorySnapshot? {
        if (rootUriString.isEmpty()) return null
        val key = buildDirCacheKey(rootUriString, relativePath)
        directoryCache[key]?.let { return it }
        val fromDisk = diskIndexCache.readSnapshot(key)
        if (fromDisk != null) {
            directoryCache[key] = fromDisk
        }
        return fromDisk
    }

    fun getCachedAllFolders(
        savedFolderUri: String,
        selectedFolderIds: Set<String>?,
        usbFolderUri: String = "",
        sdFolderUri: String = ""
    ): List<VideoFileItem>? {
        val key = buildAllCacheKey(savedFolderUri, selectedFolderIds, usbFolderUri, sdFolderUri)
        return allFoldersCache[key]
    }

    private fun buildAllCacheKey(
        savedFolderUri: String,
        selectedFolderIds: Set<String>?,
        usbFolderUri: String = "",
        sdFolderUri: String = ""
    ): String {
        val sel = selectedFolderIds?.sorted()?.joinToString(",") ?: "__ALL__"
        return "$savedFolderUri::$usbFolderUri::$sdFolderUri::$sel"
    }

    fun invalidateAllCaches() {
        directoryCache.clear()
        allFoldersCache.clear()
        safDocumentIdCache.clear()
        diskIndexCache.clearAll()
    }

    /**
     * Resolve o nome de exibição de uma pasta SAF fora da Main Thread (evita IPC no onActivityResult).
     */
    suspend fun resolveTreeDisplayName(treeUri: Uri, fallbackName: String): String = withContext(Dispatchers.IO) {
        runCatching {
            DocumentFile.fromTreeUri(context, treeUri)?.name
                ?: treeUri.lastPathSegment
                ?: fallbackName
        }.getOrDefault(fallbackName)
    }

    /**
     * Verifica rapidamente em Dispatchers.IO se a URI/caminho do último vídeo salvo
     * ainda existe e está acessível (Pen Drive, Cartão SD ou Memória Interna).
     */
    suspend fun isVideoUriAccessible(uriString: String): Boolean = withContext(Dispatchers.IO) {
        if (uriString.isBlank()) return@withContext false
        runCatching {
            val uri = Uri.parse(uriString)
            when (uri.scheme) {
                "content" -> {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                }
                "file" -> {
                    val path = uri.path ?: return@runCatching false
                    val file = File(path)
                    file.exists() && file.isFile && file.canRead()
                }
                else -> {
                    val file = File(uriString)
                    file.exists() && file.isFile && file.canRead()
                }
            }
        }.getOrDefault(false)
    }

    /**
     * Lista subpastas imediatas + vídeos do diretório atual de forma ultrarrápida:
     * 1) Usa cache em memória (0 ms) quando já visitado (a menos que forceRefresh == true).
     * 2) Prefere acesso físico direto via java.io.File.listFiles() sempre que acessível.
     * 3) No fallback SAF, faz UMA ÚNICA query de cursor (DocumentsContract) em vez de centenas de IPCs do DocumentFile.
     * 4) Nunca roda MediaMetadataRetriever nem conta arquivos dentro de subpastas durante a listagem.
     */
    suspend fun scanDirectoryEntries(
        rootUriString: String,
        relativePath: List<String> = emptyList(),
        knownDocumentId: String? = null,
        forceRefresh: Boolean = false
    ): DirectorySnapshot = withContext(Dispatchers.IO) {
        if (rootUriString.isEmpty()) return@withContext DirectorySnapshot(emptyList(), emptyList())

        val cacheKey = buildDirCacheKey(rootUriString, relativePath)
        if (!forceRefresh) {
            directoryCache[cacheKey]?.let { return@withContext it }
        }

        val snapshot = if (rootUriString.startsWith("content://")) {
            val treeUri = Uri.parse(rootUriString)
            val directDir = tryResolvePhysicalDirectory(treeUri, relativePath)
            if (directDir != null) {
                scanDirectDirectorySnapshot(directDir, relativePath)
            } else {
                scanSafDirectoryFast(treeUri, relativePath, knownDocumentId)
            }
        } else {
            val targetDir = relativePath.fold(File(rootUriString)) { acc, seg -> File(acc, seg) }
            scanDirectDirectorySnapshot(targetDir, relativePath)
        }

        directoryCache[cacheKey] = snapshot
        if (snapshot.videos.isNotEmpty() || snapshot.subfolders.isNotEmpty()) {
            diskIndexCache.writeSnapshot(cacheKey, snapshot)
        }
        snapshot
    }

    /**
     * Tenta mapear uma URI SAF (ex: primary:Movies ou XXXX-XXXX:Videos) para o caminho físico
     * java.io.File quando o dispositivo concede leitura direta (muito mais rápido em Pen Drives USB).
     */
    private fun tryResolvePhysicalDirectory(treeUri: Uri, relativePath: List<String>): File? {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val parts = treeDocId.split(":", limit = 2)
        if (parts.isEmpty()) return null
        val volumeId = parts[0]
        val subPath = parts.getOrNull(1).orEmpty().trim('/')

        val candidateRoots = mutableListOf<File>()
        if (volumeId.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()?.let { candidateRoots.add(it) }
        } else if (volumeId.isNotBlank()) {
            candidateRoots.add(File("/storage/$volumeId"))
            candidateRoots.add(File("/mnt/media_rw/$volumeId"))
            candidateRoots.add(File("/mnt/usb_storage/$volumeId"))
            candidateRoots.add(File("/mnt/external_sd/$volumeId"))
        }

        for (base in candidateRoots) {
            var dir = if (subPath.isNotEmpty()) File(base, subPath) else base
            for (seg in relativePath) {
                dir = File(dir, seg)
            }
            if (dir.exists() && dir.isDirectory && dir.canRead() && dir.listFiles() != null) {
                return dir
            }
        }
        return null
    }

    /**
     * Listagem SAF de altíssima performance usando 1 única query de cursor por pasta
     * (evita os 4 IPCs por arquivo da API DocumentFile.listFiles()).
     */
    private fun scanSafDirectoryFast(
        treeUri: Uri,
        relativePath: List<String>,
        knownDocumentId: String?
    ): DirectorySnapshot {
        val targetDocId = resolveSafDocumentIdFast(treeUri, relativePath, knownDocumentId)
            ?: return DirectorySnapshot(emptyList(), emptyList())

        val currentName = relativePath.lastOrNull()
            ?: targetDocId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Pasta USB" }
        val currentFolderId = "saf:" + relativePath.joinToString("/")

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, targetDocId)
        val subfolders = mutableListOf<FolderEntry>()
        val videos = mutableListOf<VideoFileItem>()

        runCatching {
            context.contentResolver.query(
                childrenUri,
                SAF_CHILD_PROJECTION,
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (docId.isNullOrEmpty() || name.isNullOrEmpty() || name.startsWith(".")) continue

                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val childPath = relativePath + name
                        val childKey = buildDirCacheKey(treeUri.toString(), childPath)
                        safDocumentIdCache[childKey] = docId
                        subfolders.add(
                            FolderEntry(
                                id = "saf:" + childPath.joinToString("/"),
                                name = name,
                                relativePath = childPath,
                                sourceLabel = "Pen Drive / Pasta SAF",
                                depth = childPath.size,
                                videoCount = -1,
                                documentId = docId
                            )
                        )
                    } else {
                        val ext = name.substringAfterLast('.', "").lowercase()
                        if (ext in VIDEO_EXTENSIONS) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                            val mod = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                            videos.add(
                                VideoFileItem(
                                    id = docUri.toString(),
                                    uri = docUri,
                                    name = name,
                                    sizeBytes = size,
                                    lastModified = mod,
                                    isSafDocument = true,
                                    folderName = currentName,
                                    folderId = currentFolderId
                                )
                            )
                        }
                    }
                }
            }
        }

        return DirectorySnapshot(
            subfolders = subfolders.sortedBy { it.normalizedName },
            videos = videos
        )
    }

    private fun resolveSafDocumentIdFast(
        treeUri: Uri,
        relativePath: List<String>,
        knownDocumentId: String?
    ): String? {
        if (!knownDocumentId.isNullOrEmpty()) return knownDocumentId
        val cacheKey = buildDirCacheKey(treeUri.toString(), relativePath)
        safDocumentIdCache[cacheKey]?.let { return it }

        var currentDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        if (relativePath.isEmpty()) {
            safDocumentIdCache[cacheKey] = currentDocId
            return currentDocId
        }

        val walked = mutableListOf<String>()
        for (segment in relativePath) {
            walked.add(segment)
            val segKey = buildDirCacheKey(treeUri.toString(), walked)
            val cached = safDocumentIdCache[segKey]
            if (cached != null) {
                currentDocId = cached
                continue
            }
            val foundId = findChildDirectoryId(treeUri, currentDocId, segment) ?: return null
            safDocumentIdCache[segKey] = foundId
            currentDocId = foundId
        }
        return currentDocId
    }

    private fun findChildDirectoryId(treeUri: Uri, parentDocId: String, targetName: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else ""
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && name == targetName) {
                        return@use if (idCol >= 0) cursor.getString(idCol) else null
                    }
                }
                null
            }
        }.getOrNull()
    }

    /**
     * Descobre todas as pastas e subpastas disponíveis agrupadas por origem
     * (Pen Drive, Cartão SD, Memória Interna) para o modal de seleção do botão "Todas".
     */
    suspend fun discoverSelectableFolders(
        savedRootUri: String,
        usbFolderUri: String = "",
        sdFolderUri: String = "",
        activeSlot: StorageSlot = StorageSlot.USB
    ): List<FolderEntry> = withContext(Dispatchers.IO) {
        val entries = mutableListOf<FolderEntry>()

        fun collectRoot(uriStr: String, groupLabel: String, filePrefix: String, safPrefix: String) {
            if (uriStr.isEmpty()) return
            if (uriStr.startsWith("content://")) {
                val treeUri = Uri.parse(uriStr)
                val directRoot = tryResolvePhysicalDirectory(treeUri, emptyList())
                if (directRoot != null) {
                    collectDirectFolders(directRoot, emptyList(), 0, entries, groupLabel, filePrefix)
                } else {
                    val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                    if (rootId != null) {
                        val rootName = DocumentFile.fromTreeUri(context, treeUri)?.name ?: groupLabel
                        collectSafFoldersFast(treeUri, rootId, rootName, emptyList(), 0, entries, groupLabel, safPrefix)
                    }
                }
            } else {
                val rootDir = File(uriStr)
                if (rootDir.exists() && rootDir.isDirectory) {
                    collectDirectFolders(rootDir, emptyList(), 0, entries, groupLabel, filePrefix)
                }
            }
        }

        val primaryLabel = when {
            savedRootUri.isNotEmpty() && savedRootUri == usbFolderUri -> "Pen Drive"
            savedRootUri.isNotEmpty() && savedRootUri == sdFolderUri -> "Cartão SD"
            activeSlot == StorageSlot.USB -> "Pen Drive"
            activeSlot == StorageSlot.SD_CARD -> "Cartão SD"
            else -> "Memória Interna"
        }

        // 1. Raiz principal salva (mantém prefixo "file:" / "saf:" para compatibilidade com seleções já salvas)
        collectRoot(savedRootUri, primaryLabel, "file:", "saf:")

        // 2. Pen Drive configurado separadamente (caso não seja a raiz principal)
        if (usbFolderUri.isNotEmpty() && usbFolderUri != savedRootUri) {
            collectRoot(usbFolderUri, "Pen Drive", "usb_file:", "usb_saf:")
        }

        // 3. Cartão SD configurado separadamente (caso não seja a raiz principal nem o Pen Drive)
        if (sdFolderUri.isNotEmpty() && sdFolderUri != savedRootUri && sdFolderUri != usbFolderUri) {
            collectRoot(sdFolderUri, "Cartão SD", "sd_file:", "sd_saf:")
        }

        // 4. Buckets de vídeo da Memória Interna (MediaStore) ordenados alfabeticamente
        val mediaStoreByFolder = queryMediaStoreVideos().groupBy { it.folderId }
        mediaStoreByFolder.entries
            .map { (folderId, items) ->
                val displayName = items.firstOrNull()?.folderName ?: "Memória Interna"
                FolderEntry(
                    id = folderId,
                    name = displayName,
                    relativePath = emptyList(),
                    sourceLabel = "Memória Interna",
                    depth = 0,
                    videoCount = items.size
                )
            }
            .sortedBy { normalizeForSearch(it.name) }
            .forEach { entries.add(it) }

        entries.distinctBy { it.id }
    }

    /**
     * Modo "Todas as Pastas": combina vídeos das pastas e subpastas escolhidas manualmente
     * pelo usuário (ou todas disponíveis quando selectedFolderIds == null), com cache em memória.
     */
    suspend fun scanAllFoldersCombined(
        savedFolderUri: String,
        selectedFolderIds: Set<String>? = null,
        usbFolderUri: String = "",
        sdFolderUri: String = "",
        forceRefresh: Boolean = false
    ): List<VideoFileItem> = withContext(Dispatchers.IO) {
        val cacheKey = buildAllCacheKey(savedFolderUri, selectedFolderIds, usbFolderUri, sdFolderUri)
        if (!forceRefresh) {
            allFoldersCache[cacheKey]?.let { return@withContext it }
        }

        val uniqueById = LinkedHashMap<String, VideoFileItem>()
        val seenNameAndSize = HashSet<Pair<String, Long>>()

        fun scanRoot(uriStr: String, filePrefix: String, safPrefix: String) {
            if (uriStr.isEmpty()) return
            val fromRoot = if (uriStr.startsWith("content://")) {
                val treeUri = Uri.parse(uriStr)
                val directRoot = tryResolvePhysicalDirectory(treeUri, emptyList())
                if (directRoot != null) {
                    scanDirectDirectory(directRoot, recursive = true, idPrefix = filePrefix)
                } else {
                    scanSafTreeFast(treeUri, idPrefix = safPrefix)
                }
            } else {
                scanDirectDirectory(File(uriStr), recursive = true, idPrefix = filePrefix)
            }
            fromRoot
                .filter { selectedFolderIds == null || it.folderId in selectedFolderIds }
                .forEach {
                    uniqueById[it.id] = it
                    seenNameAndSize.add(it.name to it.sizeBytes)
                }
        }

        scanRoot(savedFolderUri, "file:", "saf:")
        if (usbFolderUri.isNotEmpty() && usbFolderUri != savedFolderUri) {
            scanRoot(usbFolderUri, "usb_file:", "usb_saf:")
        }
        if (sdFolderUri.isNotEmpty() && sdFolderUri != savedFolderUri && sdFolderUri != usbFolderUri) {
            scanRoot(sdFolderUri, "sd_file:", "sd_saf:")
        }

        queryMediaStoreVideos()
            .filter { selectedFolderIds == null || it.folderId in selectedFolderIds }
            .forEach { item ->
                if (seenNameAndSize.add(item.name to item.sizeBytes)) {
                    uniqueById[item.id] = item
                }
            }

        val result = uniqueById.values.toList()
        allFoldersCache[cacheKey] = result
        result
    }

    private fun collectSafFoldersFast(
        treeUri: Uri,
        docId: String,
        displayName: String,
        path: List<String>,
        depth: Int,
        out: MutableList<FolderEntry>,
        sourceLabel: String = "Pen Drive",
        idPrefix: String = "saf:"
    ) {
        if (depth > 6) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val subDirs = mutableListOf<Pair<String, String>>()
        var directVideos = 0

        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val childId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else ""
                    if (childId.isNullOrEmpty() || name.isNullOrEmpty() || name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        subDirs.add(childId to name)
                    } else if (name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS) {
                        directVideos++
                    }
                }
            }
        }

        out.add(
            FolderEntry(
                id = idPrefix + path.joinToString("/"),
                name = displayName,
                relativePath = path,
                sourceLabel = sourceLabel,
                depth = depth,
                videoCount = directVideos,
                documentId = docId
            )
        )

        subDirs
            .sortedBy { normalizeForSearch(it.second) }
            .forEach { (subId, subName) ->
                collectSafFoldersFast(
                    treeUri = treeUri,
                    docId = subId,
                    displayName = subName,
                    path = path + subName,
                    depth = depth + 1,
                    out = out,
                    sourceLabel = sourceLabel,
                    idPrefix = idPrefix
                )
            }
    }

    private fun scanDirectDirectorySnapshot(current: File, relativePath: List<String>): DirectorySnapshot {
        if (!current.exists() || !current.isDirectory) return DirectorySnapshot(emptyList(), emptyList())
        val currentFolderId = "file:" + relativePath.joinToString("/")

        val children = current.listFiles().orEmpty()
        val subfolders = mutableListOf<FolderEntry>()
        val videos = mutableListOf<VideoFileItem>()

        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                val childPath = relativePath + name
                subfolders.add(
                    FolderEntry(
                        id = "file:" + childPath.joinToString("/"),
                        name = name,
                        relativePath = childPath,
                        sourceLabel = "Armazenamento Direto",
                        depth = childPath.size,
                        videoCount = -1
                    )
                )
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext in VIDEO_EXTENSIONS) {
                    videos.add(
                        VideoFileItem(
                            id = child.absolutePath,
                            uri = Uri.fromFile(child),
                            name = name,
                            sizeBytes = child.length(),
                            lastModified = child.lastModified(),
                            isSafDocument = false,
                            folderName = current.name,
                            folderId = currentFolderId
                        )
                    )
                }
            }
        }

        return DirectorySnapshot(
            subfolders = subfolders.sortedBy { it.normalizedName },
            videos = videos
        )
    }

    private fun collectDirectFolders(
        dir: File,
        path: List<String>,
        depth: Int,
        out: MutableList<FolderEntry>,
        sourceLabel: String = "Pen Drive",
        idPrefix: String = "file:"
    ) {
        if (depth > 6) return
        val children = dir.listFiles().orEmpty()
        val directVideos = children.count { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS }
        out.add(
            FolderEntry(
                id = idPrefix + path.joinToString("/"),
                name = dir.name.ifBlank { "Raiz" },
                relativePath = path,
                sourceLabel = sourceLabel,
                depth = depth,
                videoCount = directVideos
            )
        )
        children
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { normalizeForSearch(it.name) }
            .forEach { sub ->
                collectDirectFolders(
                    dir = sub,
                    path = path + sub.name,
                    depth = depth + 1,
                    out = out,
                    sourceLabel = sourceLabel,
                    idPrefix = idPrefix
                )
            }
    }

    private fun scanSafTreeFast(treeUri: Uri, idPrefix: String = "saf:"): List<VideoFileItem> {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return emptyList()
        val collected = mutableListOf<VideoFileItem>()

        fun walk(docId: String, dirName: String, path: List<String>, depth: Int) {
            if (depth > 8) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val folderId = idPrefix + path.joinToString("/")
            val nextDirs = mutableListOf<Pair<String, String>>()

            runCatching {
                context.contentResolver.query(
                    childrenUri,
                    SAF_CHILD_PROJECTION,
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    while (cursor.moveToNext()) {
                        val childId = if (idCol >= 0) cursor.getString(idCol) else null
                        val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                        val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else ""
                        if (childId.isNullOrEmpty() || name.isNullOrEmpty() || name.startsWith(".")) continue
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            nextDirs.add(childId to name)
                        } else if (name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                            val mod = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                            collected.add(
                                VideoFileItem(
                                    id = docUri.toString(),
                                    uri = docUri,
                                    name = name,
                                    sizeBytes = size,
                                    lastModified = mod,
                                    isSafDocument = true,
                                    folderName = dirName,
                                    folderId = folderId
                                )
                            )
                        }
                    }
                }
            }

            nextDirs.forEach { (subId, subName) ->
                walk(subId, subName, path + subName, depth + 1)
            }
        }

        val rootName = DocumentFile.fromTreeUri(context, treeUri)?.name ?: "Pasta USB"
        walk(rootId, rootName, emptyList(), 0)
        return collected
    }

    private fun scanDirectDirectory(
        dir: File,
        recursive: Boolean,
        idPrefix: String = "file:"
    ): List<VideoFileItem> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val sequence = if (recursive) dir.walkTopDown().maxDepth(8) else dir.listFiles().orEmpty().asSequence()
        return sequence
            .filter { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS }
            .map { file ->
                val relDir = file.parentFile?.relativeToOrNull(dir)?.path.orEmpty()
                val folderId = idPrefix + if (relDir == ".") "" else relDir
                VideoFileItem(
                    id = file.absolutePath,
                    uri = Uri.fromFile(file),
                    name = file.name,
                    sizeBytes = file.length(),
                    lastModified = file.lastModified(),
                    isSafDocument = false,
                    folderName = file.parentFile?.name ?: "Armazenamento",
                    folderId = folderId
                )
            }
            .toList()
    }

    private fun queryMediaStoreVideos(): List<VideoFileItem> {
        val results = mutableListOf<VideoFileItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.BUCKET_ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "\${MediaStore.Video.Media.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val bucketIdCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID)
                val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val bucketId = cursor.getString(bucketIdCol) ?: "default"
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    results.add(
                        VideoFileItem(
                            id = contentUri.toString(),
                            uri = contentUri,
                            name = name,
                            sizeBytes = cursor.getLong(sizeCol),
                            lastModified = cursor.getLong(modCol) * 1000L,
                            isSafDocument = true,
                            folderName = cursor.getString(bucketCol) ?: "Dispositivo",
                            folderId = "bucket:$bucketId"
                        )
                    )
                }
            }
        }
        return results
    }

    suspend fun deleteVideo(item: VideoFileItem): Boolean = withContext(Dispatchers.IO) {
        val deleted = if (item.isSafDocument) {
            DocumentFile.fromSingleUri(context, item.uri)?.delete() == true
        } else {
            File(item.id).delete()
        }
        if (deleted) {
            invalidateAllCaches()
        }
        deleted
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/data/PreferencesManager.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Persistência lazy (@Immutable) da última pasta, retomada automática, iniciar com a multimídia, tema e escala de UI',
    content: `package com.autocine.player.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.autocine.player.ui.theme.AppColorTheme
import com.autocine.player.ui.theme.UiScaleLevel
import com.autocine.player.vlc.AspectRatioOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val Context.dataStore by preferencesDataStore(name = "autocine_prefs")

@Immutable
enum class PlaybackMode(val label: String) {
    SEQUENTIAL("Sequencial"),
    SHUFFLE("Aleatório"),
    REPEAT_ONE("Repetir");

    fun next(): PlaybackMode = entries[(ordinal + 1) % entries.size]
}

@Immutable
enum class StorageSlot(val label: String) {
    ALL("Todas"),
    USB("Pen Drive"),
    SD_CARD("Cartão SD"),
    INTERNAL("Interna")
}

/**
 * Snapshot persistido de forma síncrona (SharedPreferences) para retomar automaticamente
 * o último vídeo, pasta/subpasta de origem e posição exata mesmo se o app for fechado abruptamente.
 */
@Immutable
data class LastPlaybackSnapshot(
    val videoId: String = "",
    val videoUri: String = "",
    val videoName: String = "",
    val folderUri: String = "",
    val folderName: String = "",
    val relativePath: List<String> = emptyList(),
    val storageSlot: StorageSlot = StorageSlot.USB,
    val isAllFoldersMode: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

@Immutable
data class SavedPlayerPrefs(
    val folderUri: String = "",
    val folderDisplayName: String = "Selecione uma pasta (USB / SD / Interna)",
    val activeStorageSlot: StorageSlot = StorageSlot.USB,
    val usbFolderUri: String = "",
    val usbFolderName: String = "Pen Drive",
    val sdFolderUri: String = "",
    val sdFolderName: String = "Cartão SD",
    val playAllFolders: Boolean = false,
    val allFilterCustomized: Boolean = false,
    val selectedAllFolderIds: Set<String> = emptySet(),
    val lastVideoId: String = "",
    val lastPositionMs: Long = 0L,
    val playbackMode: PlaybackMode = PlaybackMode.SEQUENTIAL,
    val aspectRatio: AspectRatioOption = AspectRatioOption.FIT,
    val sortOrder: SortOrder = SortOrder.NAME_ASC,
    val uiScaleLevel: UiScaleLevel = UiScaleLevel.DEFAULT,
    val colorTheme: AppColorTheme = AppColorTheme.AUTOMOTIVE_BLUE,
    val startOnBoot: Boolean = true,
    val volumePercent: Int = 100
)

class PreferencesManager(private val context: Context) {

    companion object {
        private const val RESUME_PREFS_NAME = "autocine_resume_sync"
        private const val PATH_SEPARATOR = "\\u001F"

        private const val SYNC_VIDEO_ID = "sync_video_id"
        private const val SYNC_VIDEO_URI = "sync_video_uri"
        private const val SYNC_VIDEO_NAME = "sync_video_name"
        private const val SYNC_FOLDER_URI = "sync_folder_uri"
        private const val SYNC_FOLDER_NAME = "sync_folder_name"
        private const val SYNC_RELATIVE_PATH = "sync_relative_path"
        private const val SYNC_STORAGE_SLOT = "sync_storage_slot"
        private const val SYNC_IS_ALL_MODE = "sync_is_all_mode"
        private const val SYNC_POSITION_MS = "sync_position_ms"
        private const val SYNC_DURATION_MS = "sync_duration_ms"
        private const val SYNC_START_ON_BOOT = "sync_start_on_boot"
        private const val SYNC_VOLUME_PERCENT = "sync_volume_percent"
    }

    private val syncStorageContext: Context by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.applicationContext.createDeviceProtectedStorageContext() ?: context.applicationContext
        } else {
            context.applicationContext
        }
    }

    // Lazy para evitar leitura síncrona de XML em disco durante o onCreate() na Main Thread
    private val resumePrefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        syncStorageContext.getSharedPreferences(
            RESUME_PREFS_NAME,
            Context.MODE_PRIVATE
        )
    }

    private object Keys {
        val FOLDER_URI = stringPreferencesKey("saved_folder_uri")
        val FOLDER_NAME = stringPreferencesKey("saved_folder_name")
        val ACTIVE_STORAGE_SLOT = stringPreferencesKey("active_storage_slot")
        val USB_FOLDER_URI = stringPreferencesKey("usb_folder_uri")
        val USB_FOLDER_NAME = stringPreferencesKey("usb_folder_name")
        val SD_FOLDER_URI = stringPreferencesKey("sd_folder_uri")
        val SD_FOLDER_NAME = stringPreferencesKey("sd_folder_name")
        val PLAY_ALL_FOLDERS = booleanPreferencesKey("play_all_folders")
        val ALL_FILTER_CUSTOMIZED = booleanPreferencesKey("all_filter_customized")
        val SELECTED_ALL_FOLDERS = stringSetPreferencesKey("selected_all_folders")
        val LAST_VIDEO_ID = stringPreferencesKey("last_video_id")
        val LAST_POSITION_MS = longPreferencesKey("last_position_ms")
        val PLAYBACK_MODE = stringPreferencesKey("playback_mode")
        val ASPECT_RATIO = stringPreferencesKey("aspect_ratio")
        val SORT_ORDER = stringPreferencesKey("sort_order")
        val UI_SCALE_LEVEL = stringPreferencesKey("ui_scale_level")
        val COLOR_THEME = stringPreferencesKey("color_theme")
        val START_ON_BOOT = booleanPreferencesKey("start_on_boot")
        val VOLUME_PERCENT = intPreferencesKey("volume_percent")
    }

    val prefsFlow: Flow<SavedPlayerPrefs> = context.dataStore.data.map { prefs ->
        SavedPlayerPrefs(
            folderUri = prefs[Keys.FOLDER_URI].orEmpty(),
            folderDisplayName = prefs[Keys.FOLDER_NAME] ?: "Selecione uma pasta (USB / SD / Interna)",
            activeStorageSlot = prefs[Keys.ACTIVE_STORAGE_SLOT]
                ?.let { runCatching { StorageSlot.valueOf(it) }.getOrNull() }
                ?: StorageSlot.USB,
            usbFolderUri = prefs[Keys.USB_FOLDER_URI].orEmpty(),
            usbFolderName = prefs[Keys.USB_FOLDER_NAME] ?: "Pen Drive",
            sdFolderUri = prefs[Keys.SD_FOLDER_URI].orEmpty(),
            sdFolderName = prefs[Keys.SD_FOLDER_NAME] ?: "Cartão SD",
            playAllFolders = prefs[Keys.PLAY_ALL_FOLDERS] ?: false,
            allFilterCustomized = prefs[Keys.ALL_FILTER_CUSTOMIZED] ?: false,
            selectedAllFolderIds = prefs[Keys.SELECTED_ALL_FOLDERS] ?: emptySet(),
            lastVideoId = prefs[Keys.LAST_VIDEO_ID].orEmpty(),
            lastPositionMs = (prefs[Keys.LAST_POSITION_MS] ?: 0L).coerceAtLeast(0L),
            playbackMode = prefs[Keys.PLAYBACK_MODE]
                ?.let { runCatching { PlaybackMode.valueOf(it) }.getOrNull() }
                ?: PlaybackMode.SEQUENTIAL,
            aspectRatio = prefs[Keys.ASPECT_RATIO]
                ?.let { runCatching { AspectRatioOption.valueOf(it) }.getOrNull() }
                ?: AspectRatioOption.FIT,
            sortOrder = prefs[Keys.SORT_ORDER]
                ?.let { runCatching { SortOrder.valueOf(it) }.getOrNull() }
                ?: SortOrder.NAME_ASC,
            uiScaleLevel = prefs[Keys.UI_SCALE_LEVEL]
                ?.let { runCatching { UiScaleLevel.valueOf(it) }.getOrNull() }
                ?: UiScaleLevel.DEFAULT,
            colorTheme = prefs[Keys.COLOR_THEME]
                ?.let { runCatching { AppColorTheme.valueOf(it) }.getOrNull() }
                ?: AppColorTheme.AUTOMOTIVE_BLUE,
            startOnBoot = prefs[Keys.START_ON_BOOT] ?: resumePrefs.getBoolean(SYNC_START_ON_BOOT, true),
            volumePercent = (prefs[Keys.VOLUME_PERCENT] ?: resumePrefs.getInt(SYNC_VOLUME_PERCENT, 100)).coerceIn(0, 100)
        )
    }

    fun readLastPlaybackSync(): LastPlaybackSnapshot {
        val rawPath = resumePrefs.getString(SYNC_RELATIVE_PATH, "").orEmpty()
        val relPath = if (rawPath.isEmpty()) emptyList() else rawPath.split(PATH_SEPARATOR).filter { it.isNotEmpty() }
        val slot = resumePrefs.getString(SYNC_STORAGE_SLOT, null)
            ?.let { runCatching { StorageSlot.valueOf(it) }.getOrNull() }
            ?: StorageSlot.USB
        return LastPlaybackSnapshot(
            videoId = resumePrefs.getString(SYNC_VIDEO_ID, "").orEmpty(),
            videoUri = resumePrefs.getString(SYNC_VIDEO_URI, "").orEmpty(),
            videoName = resumePrefs.getString(SYNC_VIDEO_NAME, "").orEmpty(),
            folderUri = resumePrefs.getString(SYNC_FOLDER_URI, "").orEmpty(),
            folderName = resumePrefs.getString(SYNC_FOLDER_NAME, "").orEmpty(),
            relativePath = relPath,
            storageSlot = slot,
            isAllFoldersMode = resumePrefs.getBoolean(SYNC_IS_ALL_MODE, false),
            positionMs = resumePrefs.getLong(SYNC_POSITION_MS, 0L).coerceAtLeast(0L),
            durationMs = resumePrefs.getLong(SYNC_DURATION_MS, 0L).coerceAtLeast(0L)
        )
    }

    fun saveLastPlaybackSync(snapshot: LastPlaybackSnapshot, commitImmediately: Boolean = false) {
        val editor = resumePrefs.edit()
            .putString(SYNC_VIDEO_ID, snapshot.videoId)
            .putString(SYNC_VIDEO_URI, snapshot.videoUri)
            .putString(SYNC_VIDEO_NAME, snapshot.videoName)
            .putString(SYNC_FOLDER_URI, snapshot.folderUri)
            .putString(SYNC_FOLDER_NAME, snapshot.folderName)
            .putString(SYNC_RELATIVE_PATH, snapshot.relativePath.joinToString(PATH_SEPARATOR))
            .putString(SYNC_STORAGE_SLOT, snapshot.storageSlot.name)
            .putBoolean(SYNC_IS_ALL_MODE, snapshot.isAllFoldersMode)
            .putLong(SYNC_POSITION_MS, snapshot.positionMs.coerceAtLeast(0L))
            .putLong(SYNC_DURATION_MS, snapshot.durationMs.coerceAtLeast(0L))
        if (commitImmediately) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    fun saveLastPositionSync(positionMs: Long, durationMs: Long, commitImmediately: Boolean = false) {
        val editor = resumePrefs.edit()
            .putLong(SYNC_POSITION_MS, positionMs.coerceAtLeast(0L))
            .putLong(SYNC_DURATION_MS, durationMs.coerceAtLeast(0L))
        if (commitImmediately) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    suspend fun saveFolder(uri: String, displayName: String, slot: StorageSlot = StorageSlot.USB) {
        context.dataStore.edit {
            it[Keys.FOLDER_URI] = uri
            it[Keys.FOLDER_NAME] = displayName
            it[Keys.ACTIVE_STORAGE_SLOT] = slot.name
            it[Keys.PLAY_ALL_FOLDERS] = false
            when (slot) {
                StorageSlot.USB -> {
                    it[Keys.USB_FOLDER_URI] = uri
                    it[Keys.USB_FOLDER_NAME] = displayName
                }
                StorageSlot.SD_CARD -> {
                    it[Keys.SD_FOLDER_URI] = uri
                    it[Keys.SD_FOLDER_NAME] = displayName
                }
                else -> Unit
            }
        }
    }

    suspend fun savePlayAllFolders(enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.PLAY_ALL_FOLDERS] = enabled
            if (enabled) {
                it[Keys.ACTIVE_STORAGE_SLOT] = StorageSlot.ALL.name
            }
        }
    }

    suspend fun saveSelectedAllFolders(ids: Set<String>?) {
        context.dataStore.edit {
            if (ids == null) {
                it[Keys.ALL_FILTER_CUSTOMIZED] = false
                it.remove(Keys.SELECTED_ALL_FOLDERS)
            } else {
                it[Keys.ALL_FILTER_CUSTOMIZED] = true
                it[Keys.SELECTED_ALL_FOLDERS] = ids
            }
        }
    }

    suspend fun saveLastVideoId(id: String) {
        context.dataStore.edit { it[Keys.LAST_VIDEO_ID] = id }
    }

    suspend fun saveLastPositionMs(positionMs: Long) {
        context.dataStore.edit { it[Keys.LAST_POSITION_MS] = positionMs.coerceAtLeast(0L) }
    }

    suspend fun savePlaybackMode(mode: PlaybackMode) {
        context.dataStore.edit { it[Keys.PLAYBACK_MODE] = mode.name }
    }

    suspend fun saveAspectRatio(ratio: AspectRatioOption) {
        context.dataStore.edit { it[Keys.ASPECT_RATIO] = ratio.name }
    }

    suspend fun saveSortOrder(order: SortOrder) {
        context.dataStore.edit { it[Keys.SORT_ORDER] = order.name }
    }

    suspend fun saveUiScaleLevel(level: UiScaleLevel) {
        context.dataStore.edit { it[Keys.UI_SCALE_LEVEL] = level.name }
    }

    suspend fun saveColorTheme(theme: AppColorTheme) {
        context.dataStore.edit { it[Keys.COLOR_THEME] = theme.name }
    }

    fun isStartOnBootEnabledSync(): Boolean =
        resumePrefs.getBoolean(SYNC_START_ON_BOOT, true)

    suspend fun saveStartOnBoot(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            resumePrefs.edit().putBoolean(SYNC_START_ON_BOOT, enabled).commit()
        }
        context.dataStore.edit { it[Keys.START_ON_BOOT] = enabled }
    }

    fun readVolumePercentSync(): Int =
        resumePrefs.getInt(SYNC_VOLUME_PERCENT, 100).coerceIn(0, 100)

    fun saveVolumePercentSync(percent: Int) {
        resumePrefs.edit().putInt(SYNC_VOLUME_PERCENT, percent.coerceIn(0, 100)).apply()
    }

    suspend fun saveVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        resumePrefs.edit().putInt(SYNC_VOLUME_PERCENT, clamped).apply()
        context.dataStore.edit { it[Keys.VOLUME_PERCENT] = clamped }
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/service/VideoPlaybackService.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Foreground Service (mediaPlayback) + MediaSession + retorno automático de Boot/ACC/Sleep na Essgoo',
    content: `package com.autocine.player.service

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
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/receiver/BootReceiver.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'BroadcastReceiver para inicializar o VIDEON automaticamente ao ligar o carro (Boot, QuickBoot, ACC, USB)',
    content: `package com.autocine.player.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.autocine.player.MainActivity
import com.autocine.player.data.PreferencesManager
import com.autocine.player.service.VideoPlaybackService

/**
 * Inicializa automaticamente o VIDEON quando a central multimídia é ligada
 * (Cold Boot, QuickBoot ACC da Essgoo/AC8227L, alimentação ACC ou montagem do Pen Drive),
 * caso a opção "Iniciar com a Multimídia" esteja ativada nas Configurações.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private val BOOT_AND_ACC_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "autochips.intent.action.QB_POWERON",
            "com.autochips.action.QB_POWERON",
            "com.xyauto.broadcast.ACC_ON",
            "com.atc.action.ACC_ON",
            "android.intent.action.ACC_ON",
            "com.car.acc.on",
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_MEDIA_MOUNTED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action !in BOOT_AND_ACC_ACTIONS) return

        // Leitura síncrona compatível com Direct Boot / Cold Boot
        val prefs = PreferencesManager(ctx)
        if (!prefs.isStartOnBootEnabledSync()) return

        // 1) Inicia o Foreground Service com agendamento escalonado (3.5s) para ganhar foco
        //    depois que o launcher da central Essgoo terminar de carregar e o USB montar.
        runCatching {
            VideoPlaybackService.startForBootAutoLaunch(ctx, action)
        }

        // 2) Se a permissão "Sobrepor Apps" (SYSTEM_ALERT_WINDOW) estiver concedida,
        //    também tenta abrir imediatamente como garantia extra.
        if (runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)) {
            runCatching {
                val launchIntent = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                    putExtra("launched_from_boot", true)
                }
                ctx.startActivity(launchIntent)
            }
        }
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/update/AppUpdateManager.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Auto-Update in-app via GitHub Releases (sem bibliotecas externas) com seleção automática de ABI e instalação FileProvider',
    content: `package com.autocine.player.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.autocine.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

@Immutable
data class UpdateReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val abi: String
)

@Immutable
sealed class UpdateStatus {
    data object Idle : UpdateStatus()
    data object Checking : UpdateStatus()
    data object UpToDate : UpdateStatus()
    data class Available(val info: UpdateReleaseInfo) : UpdateStatus()
    data class Downloading(val info: UpdateReleaseInfo, val progress: Float) : UpdateStatus()
    data class ReadyToInstall(val info: UpdateReleaseInfo, val apkFile: File) : UpdateStatus()
    data class Error(val message: String) : UpdateStatus()
}

/**
 * Gerenciador leve de atualização automática in-app (sem bibliotecas externas).
 * Consulta \`update-manifest.json\` publicado no GitHub Releases, escolhe automaticamente
 * a arquitetura exata da multimídia (armeabi-v7a / arm64-v8a / x86_64) e aciona o
 * instalador nativo do Android preservando todos os dados do usuário.
 */
object AppUpdateManager {

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return runCatching {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    suspend fun checkForUpdate(context: Context): UpdateStatus = withContext(Dispatchers.IO) {
        if (!isNetworkAvailable(context)) {
            return@withContext UpdateStatus.Error("Sem conexão com a internet.")
        }

        val rawJson = runCatching {
            val conn = (URL(BuildConfig.UPDATE_MANIFEST_URL).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "VIDEON/\${BuildConfig.VERSION_NAME}")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    return@withContext UpdateStatus.Error("Nenhuma atualização publicada ainda (HTTP \${conn.responseCode}).")
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            return@withContext UpdateStatus.Error("Falha ao verificar: \${err.message ?: "rede indisponível"}")
        }

        runCatching {
            val root = JSONObject(rawJson)
            val remoteCode = root.optInt("versionCode", 0)
            val remoteName = root.optString("versionName", "")
            val notes = root.optString("notes", "Melhorias de velocidade e estabilidade.")
            val apksObj = root.optJSONObject("apks") ?: JSONObject()

            if (remoteCode <= BuildConfig.VERSION_CODE) {
                return@withContext UpdateStatus.UpToDate
            }

            // Seleciona automaticamente o APK compatível com a CPU do aparelho
            val supportedAbis = Build.SUPPORTED_ABIS.toList()
            var chosenAbi = ""
            var chosenUrl = ""
            for (abi in supportedAbis) {
                val url = apksObj.optString(abi, "")
                if (url.startsWith("http")) {
                    chosenAbi = abi
                    chosenUrl = url
                    break
                }
            }
            if (chosenUrl.isEmpty()) {
                val fallback = apksObj.optString("armeabi-v7a", "")
                if (fallback.startsWith("http")) {
                    chosenAbi = "armeabi-v7a"
                    chosenUrl = fallback
                }
            }
            if (chosenUrl.isEmpty()) {
                return@withContext UpdateStatus.Error("APK compatível (\${supportedAbis.joinToString()}) não encontrado.")
            }

            UpdateStatus.Available(
                UpdateReleaseInfo(
                    versionCode = remoteCode,
                    versionName = remoteName.ifBlank { "v$remoteCode" },
                    notes = notes,
                    apkUrl = chosenUrl,
                    abi = chosenAbi
                )
            )
        }.getOrElse {
            UpdateStatus.Error("Manifesto de atualização inválido.")
        }
    }

    suspend fun downloadUpdate(
        context: Context,
        info: UpdateReleaseInfo,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.applicationContext.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
            }
            // Limpa APKs antigos em cache para não ocupar armazenamento interno da central
            updatesDir.listFiles()?.forEach { it.delete() }

            val outFile = File(updatesDir, "videon-\${info.versionCode}-\${info.abi}.apk")
            val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 30_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "VIDEON/\${BuildConfig.VERSION_NAME}")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("Erro no download (HTTP \${conn.responseCode})")
                }
                val totalBytes = conn.contentLengthLong
                var downloaded = 0L
                var lastReportedPct = -1

                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct / 100f)
                                }
                            }
                        }
                        output.flush()
                    }
                }
                if (outFile.length() < 100_000L) {
                    outFile.delete()
                    throw IllegalStateException("Arquivo APK incompleto.")
                }
                onProgress(1f)
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:\${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "\${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
`,
  },
  {
    path: 'app/src/main/java/com/autocine/player/viewmodel/PlayerViewModel.kt',
    category: 'core',
    language: 'kotlin',
    summary: 'Estado reativo @Immutable com PlaybackProgressState isolado, cache em disco, ordenação/busca em Dispatchers.Default e Auto-Update',
    content: `package com.autocine.player.viewmodel

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.autocine.player.data.FolderEntry
import com.autocine.player.data.LastPlaybackSnapshot
import com.autocine.player.data.PlaybackMode
import com.autocine.player.data.PreferencesManager
import com.autocine.player.data.SortOrder
import com.autocine.player.data.StorageRepository
import com.autocine.player.data.StorageSlot
import com.autocine.player.data.VideoFileItem
import com.autocine.player.service.VideoPlaybackService
import com.autocine.player.ui.theme.AppColorTheme
import com.autocine.player.ui.theme.UiScaleLevel
import com.autocine.player.update.AppUpdateManager
import com.autocine.player.update.UpdateStatus
import com.autocine.player.vlc.AspectRatioOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Estado isolado de progresso temporal (atualizado durante a reprodução),
 * mantido fora do PlayerUiState para evitar recomposições da tela inteira
 * e da LazyColumn a cada segundo.
 */
@Immutable
data class PlaybackProgressState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

@Immutable
data class PlayerUiState(
    val folderUri: String = "",
    val rootFolderName: String = "Nenhuma pasta selecionada",
    val folderName: String = "Nenhuma pasta selecionada",
    val activeStorageSlot: StorageSlot = StorageSlot.USB,
    val usbFolderUri: String = "",
    val usbFolderName: String = "Pen Drive",
    val sdFolderUri: String = "",
    val sdFolderName: String = "Cartão SD",
    val folderBreadcrumbs: List<String> = emptyList(),
    val currentSubfolders: List<FolderEntry> = emptyList(),
    val isAllFoldersMode: Boolean = false,
    val selectableAllFolders: List<FolderEntry> = emptyList(),
    val selectedAllFolderIds: Set<String>? = null,
    val isAllFilterDialogOpen: Boolean = false,
    val isSettingsOpen: Boolean = false,
    val uiScaleLevel: UiScaleLevel = UiScaleLevel.DEFAULT,
    val colorTheme: AppColorTheme = AppColorTheme.AUTOMOTIVE_BLUE,
    val startOnBoot: Boolean = true,
    val volumePercent: Int = 100,
    val allVideos: List<VideoFileItem> = emptyList(),
    val browsedVideos: List<VideoFileItem> = emptyList(),
    val visibleVideos: List<VideoFileItem> = emptyList(),
    val currentVideo: VideoFileItem? = null,
    val currentIndexInFolder: Int = -1,
    val isPlaying: Boolean = false,
    val playbackMode: PlaybackMode = PlaybackMode.SEQUENTIAL,
    val aspectRatio: AspectRatioOption = AspectRatioOption.FIT,
    val sortOrder: SortOrder = SortOrder.NAME_ASC,
    val searchQuery: String = "",
    val isSplitScreen: Boolean = false,
    val isInPipMode: Boolean = false,
    val isScanning: Boolean = false,
    val pendingDeleteItem: VideoFileItem? = null
)

class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = StorageRepository(application)
    private val prefs = PreferencesManager(application)

    private var service: VideoPlaybackService? = null
    private val shuffleBackStack = ArrayDeque<String>()
    private var searchSortJob: Job? = null

    private var savedResumeVideoId: String = ""
    private var savedResumePositionMs: Long = 0L
    private var lastPositionSavedElapsedMs: Long = 0L

    // Metadados da pasta/origem da fila atualmente em reprodução (salvos para retomada exata ao reabrir o app)
    private var activeQueueRootUri: String = ""
    private var activeQueueRootName: String = ""
    private var activeQueueRelativePath: List<String> = emptyList()
    private var activeQueueStorageSlot: StorageSlot = StorageSlot.USB
    private var activeQueueIsAllMode: Boolean = false

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _playbackProgress = MutableStateFlow(PlaybackProgressState())
    val playbackProgress: StateFlow<PlaybackProgressState> = _playbackProgress.asStateFlow()

    private val _updateStatus = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val updateStatus: StateFlow<UpdateStatus> = _updateStatus.asStateFlow()
    private var updateJob: Job? = null

    init {
        viewModelScope.launch {
            // Verificação silenciosa de nova versão após 4s (zero impacto no cold start)
            delay(4000L)
            checkForAppUpdate(manual = false)
        }
        viewModelScope.launch {
            // Carrega DataStore e SharedPreferences fora da Main Thread para o 1º frame renderizar sem bloqueio
            val (saved, syncResume) = withContext(Dispatchers.IO) {
                prefs.prefsFlow.first() to prefs.readLastPlaybackSync()
            }
            val savedSelection = if (saved.allFilterCustomized) saved.selectedAllFolderIds else null

            val rawPos = syncResume.positionMs.coerceAtLeast(saved.lastPositionMs)
            val rawDur = syncResume.durationMs
            // Se o vídeo já estava nos últimos 5 segundos, reinicia do começo ao reabrir
            val effectiveResumeMs = if (rawDur > 10_000L && rawPos >= rawDur - 5_000L) 0L else rawPos

            val resumeFolderUri = syncResume.folderUri.ifEmpty { saved.folderUri }
            val resumeFolderName = syncResume.folderName.ifEmpty { saved.folderDisplayName }
            val resumeSlot = if (syncResume.videoUri.isNotEmpty()) syncResume.storageSlot else saved.activeStorageSlot
            val resumeIsAll = if (syncResume.videoUri.isNotEmpty()) syncResume.isAllFoldersMode else saved.playAllFolders
            val resumeRelPath = if (syncResume.videoUri.isNotEmpty() && !resumeIsAll) syncResume.relativePath else emptyList()

            val canResumeDirect = syncResume.videoUri.isNotEmpty() &&
                repository.isVideoUriAccessible(syncResume.videoUri)

            val restoredVideo = if (canResumeDirect) {
                val restoredId = syncResume.videoId.ifEmpty { syncResume.videoUri }
                VideoFileItem(
                    id = restoredId,
                    uri = Uri.parse(syncResume.videoUri),
                    name = syncResume.videoName.ifEmpty { "Vídeo" },
                    sizeBytes = 0L,
                    lastModified = 0L,
                    isSafDocument = syncResume.videoUri.startsWith("content://"),
                    folderName = resumeRelPath.lastOrNull() ?: resumeFolderName,
                    folderId = ""
                )
            } else {
                null
            }

            savedResumeVideoId = restoredVideo?.id ?: saved.lastVideoId
            savedResumePositionMs = effectiveResumeMs
            activeQueueRootUri = resumeFolderUri
            activeQueueRootName = resumeFolderName
            activeQueueRelativePath = resumeRelPath
            activeQueueStorageSlot = resumeSlot
            activeQueueIsAllMode = resumeIsAll

            val displayTitle = when {
                resumeIsAll -> "Todas as Pastas"
                resumeRelPath.isNotEmpty() -> resumeRelPath.last()
                else -> resumeFolderName
            }

            if (restoredVideo != null) {
                _playbackProgress.value = PlaybackProgressState(
                    positionMs = effectiveResumeMs,
                    durationMs = rawDur
                )
            }

            _uiState.update {
                it.copy(
                    folderUri = resumeFolderUri,
                    rootFolderName = resumeFolderName,
                    folderName = displayTitle,
                    activeStorageSlot = if (resumeIsAll) StorageSlot.ALL else resumeSlot,
                    usbFolderUri = saved.usbFolderUri,
                    usbFolderName = saved.usbFolderName,
                    sdFolderUri = saved.sdFolderUri,
                    sdFolderName = saved.sdFolderName,
                    folderBreadcrumbs = resumeRelPath,
                    isAllFoldersMode = resumeIsAll,
                    selectedAllFolderIds = savedSelection,
                    currentVideo = restoredVideo ?: it.currentVideo,
                    isSplitScreen = false,
                    playbackMode = saved.playbackMode,
                    aspectRatio = saved.aspectRatio,
                    sortOrder = saved.sortOrder,
                    uiScaleLevel = saved.uiScaleLevel,
                    colorTheme = saved.colorTheme,
                    startOnBoot = saved.startOnBoot,
                    volumePercent = saved.volumePercent
                )
            }
            service?.engine?.applyAspectRatio(saved.aspectRatio)

            // Se o último vídeo salvo ainda está acessível e o serviço já conectou, inicia imediatamente em tela cheia
            if (restoredVideo != null && service != null) {
                playVideo(restoredVideo, resumePositionMs = effectiveResumeMs, forceRestart = false)
            }

            // Carrega a pasta/subpasta (ou Todas) em segundo plano para popular a fila sem interromper a retomada
            if (resumeIsAll) {
                loadAllFolders(
                    savedFolderUri = resumeFolderUri,
                    selectedFolderIds = savedSelection,
                    autoResumeVideoId = savedResumeVideoId,
                    forceRefresh = false
                )
            } else if (resumeFolderUri.isNotEmpty()) {
                loadDirectory(
                    uriString = resumeFolderUri,
                    rootName = resumeFolderName,
                    slot = resumeSlot,
                    relativePath = resumeRelPath,
                    knownDocumentId = null,
                    autoResumeVideoId = savedResumeVideoId,
                    replaceActiveQueue = true,
                    forceRefresh = false
                )
            }
        }
    }

    fun bindService(playbackService: VideoPlaybackService) {
        service = playbackService
        val engine = playbackService.engine
        val currentState = _uiState.value
        engine.applyAspectRatio(currentState.aspectRatio)

        engine.onPlayingChanged = { playing ->
            _uiState.update { it.copy(isPlaying = playing) }
            val title = _uiState.value.currentVideo?.name ?: "VIDEON"
            playbackService.updateNotification(title, playing)
            if (!playing) {
                persistPlaybackPosition(commitImmediately = false)
            }
        }
        engine.onTimeChanged = { pos, dur ->
            // Atualiza exclusivamente o StateFlow isolado de progresso (zero recomposição em PlayerUiState)
            _playbackProgress.value = PlaybackProgressState(positionMs = pos, durationMs = dur)
            val now = SystemClock.elapsedRealtime()
            if (pos > 0L && now - lastPositionSavedElapsedMs >= 3000L) {
                lastPositionSavedElapsedMs = now
                savedResumePositionMs = pos
                viewModelScope.launch(Dispatchers.IO) {
                    prefs.saveLastPositionSync(pos, dur, commitImmediately = false)
                    prefs.saveLastPositionMs(pos)
                }
            }
        }
        engine.onTrackEnded = { playNext() }

        playbackService.onExternalPrev = { playPrevious() }
        playbackService.onExternalNext = { playNext() }
        playbackService.onExternalToggle = { togglePlayPause() }

        // CRÍTICO: Se o serviço em segundo plano JÁ tem mídia carregada/tocando,
        // nunca recarregamos nem reiniciamos do 00:00 — apenas sincronizamos o estado atual.
        if (engine.hasActiveMedia()) {
            val activeUri = engine.currentMediaUri
            val state = _uiState.value
            val matching = activeUri?.let { uri -> state.allVideos.firstOrNull { it.uri == uri } }
            val matchingIdx = if (matching != null) state.allVideos.indexOf(matching) else state.currentIndexInFolder
            val livePos = engine.getPositionMs()
            val liveDur = engine.getDurationMs()
            _playbackProgress.value = PlaybackProgressState(positionMs = livePos, durationMs = liveDur)
            _uiState.update {
                it.copy(
                    currentVideo = matching ?: it.currentVideo,
                    currentIndexInFolder = matchingIdx,
                    isPlaying = engine.isPlaying()
                )
            }
            return
        }

        // Cold start: nenhuma mídia carregada ainda no engine — retoma automaticamente do ponto salvo em tela cheia
        val current = _uiState.value.currentVideo
        if (current != null) {
            val resumeMs = if (current.id == savedResumeVideoId) savedResumePositionMs else 0L
            playVideo(current, resumePositionMs = resumeMs, forceRestart = false)
        }
    }

    fun persistPlaybackPosition(commitImmediately: Boolean = false) {
        val state = _uiState.value
        val video = state.currentVideo ?: return
        val progress = _playbackProgress.value
        val pos = service?.engine?.getPositionMs()?.takeIf { it > 0L } ?: progress.positionMs
        val dur = service?.engine?.getDurationMs()?.takeIf { it > 0L } ?: progress.durationMs
        savedResumePositionMs = pos
        if (commitImmediately) {
            saveCurrentSnapshotSync(video, pos, dur, commitImmediately = true)
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                saveCurrentSnapshotSync(video, pos, dur, commitImmediately = false)
                if (pos > 0L) {
                    prefs.saveLastPositionMs(pos)
                }
            }
            return
        }
        if (pos > 0L) {
            viewModelScope.launch(Dispatchers.IO) { prefs.saveLastPositionMs(pos) }
        }
    }

    private fun saveCurrentSnapshotSync(
        video: VideoFileItem,
        positionMs: Long,
        durationMs: Long,
        commitImmediately: Boolean
    ) {
        val state = _uiState.value
        val rootUri = activeQueueRootUri.ifEmpty { state.folderUri }
        val rootName = activeQueueRootName.ifEmpty { state.rootFolderName }
        prefs.saveLastPlaybackSync(
            snapshot = LastPlaybackSnapshot(
                videoId = video.id,
                videoUri = video.uri.toString(),
                videoName = video.name,
                folderUri = rootUri,
                folderName = rootName,
                relativePath = activeQueueRelativePath,
                storageSlot = activeQueueStorageSlot,
                isAllFoldersMode = activeQueueIsAllMode,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L)
            ),
            commitImmediately = commitImmediately
        )
    }

    fun onFolderSelected(uriString: String, displayName: String, slot: StorageSlot = StorageSlot.USB) {
        viewModelScope.launch {
            val resolvedName = if (displayName.isNotBlank()) {
                displayName
            } else {
                val fallback = when (slot) {
                    StorageSlot.USB -> "Pen Drive"
                    StorageSlot.SD_CARD -> "Cartão SD"
                    StorageSlot.INTERNAL -> "Memória Interna"
                    StorageSlot.ALL -> "Pasta"
                }
                repository.resolveTreeDisplayName(Uri.parse(uriString), fallback)
            }
            prefs.saveFolder(uriString, resolvedName, slot)
            _uiState.update {
                when (slot) {
                    StorageSlot.USB -> it.copy(usbFolderUri = uriString, usbFolderName = resolvedName)
                    StorageSlot.SD_CARD -> it.copy(sdFolderUri = uriString, sdFolderName = resolvedName)
                    else -> it
                }
            }
            loadDirectory(
                uriString = uriString,
                rootName = resolvedName,
                slot = slot,
                relativePath = emptyList(),
                knownDocumentId = null,
                autoResumeVideoId = "",
                replaceActiveQueue = _uiState.value.currentVideo == null,
                forceRefresh = false
            )
        }
    }

    fun selectStorageSlot(slot: StorageSlot, onRequestFolderPicker: (StorageSlot) -> Unit) {
        val state = _uiState.value
        when (slot) {
            StorageSlot.ALL -> enableAllFoldersMode()
            StorageSlot.USB -> {
                if (state.usbFolderUri.isNotEmpty() && state.activeStorageSlot != StorageSlot.USB) {
                    viewModelScope.launch {
                        prefs.saveFolder(state.usbFolderUri, state.usbFolderName, StorageSlot.USB)
                        loadDirectory(
                            uriString = state.usbFolderUri,
                            rootName = state.usbFolderName,
                            slot = StorageSlot.USB,
                            relativePath = emptyList(),
                            knownDocumentId = null,
                            autoResumeVideoId = "",
                            replaceActiveQueue = state.currentVideo == null,
                            forceRefresh = false
                        )
                    }
                } else {
                    onRequestFolderPicker(StorageSlot.USB)
                }
            }
            StorageSlot.SD_CARD -> {
                if (state.sdFolderUri.isNotEmpty() && state.activeStorageSlot != StorageSlot.SD_CARD) {
                    viewModelScope.launch {
                        prefs.saveFolder(state.sdFolderUri, state.sdFolderName, StorageSlot.SD_CARD)
                        loadDirectory(
                            uriString = state.sdFolderUri,
                            rootName = state.sdFolderName,
                            slot = StorageSlot.SD_CARD,
                            relativePath = emptyList(),
                            knownDocumentId = null,
                            autoResumeVideoId = "",
                            replaceActiveQueue = state.currentVideo == null,
                            forceRefresh = false
                        )
                    }
                } else {
                    onRequestFolderPicker(StorageSlot.SD_CARD)
                }
            }
            StorageSlot.INTERNAL -> {
                viewModelScope.launch {
                    val internalPath = withContext(Dispatchers.IO) {
                        val internalDir = Environment.getExternalStorageDirectory()
                        if (internalDir != null && internalDir.exists() && internalDir.canRead()) {
                            internalDir.absolutePath
                        } else {
                            null
                        }
                    }
                    if (internalPath != null) {
                        prefs.saveFolder(internalPath, "Memória Interna", StorageSlot.INTERNAL)
                        loadDirectory(
                            uriString = internalPath,
                            rootName = "Memória Interna",
                            slot = StorageSlot.INTERNAL,
                            relativePath = emptyList(),
                            knownDocumentId = null,
                            autoResumeVideoId = "",
                            replaceActiveQueue = state.currentVideo == null,
                            forceRefresh = false
                        )
                    } else {
                        onRequestFolderPicker(StorageSlot.INTERNAL)
                    }
                }
            }
        }
    }

    /**
     * Entra em uma subpasta instantaneamente usando cache em memória quando disponível (0 ms),
     * sem interromper o vídeo que está tocando no Mini-Player.
     */
    fun openSubfolder(entry: FolderEntry) {
        val state = _uiState.value
        if (state.folderUri.isEmpty()) return
        val cached = repository.getCachedDirectoryEntries(state.folderUri, entry.relativePath)
        if (cached != null) {
            applyInstantDirectorySnapshot(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = entry.relativePath,
                subfolders = cached.subfolders,
                videos = cached.videos
            )
            return
        }
        viewModelScope.launch {
            loadDirectory(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = entry.relativePath,
                knownDocumentId = entry.documentId.ifBlank { null },
                autoResumeVideoId = "",
                replaceActiveQueue = false,
                forceRefresh = false
            )
        }
    }

    fun navigateUpFolder() {
        val state = _uiState.value
        if (state.folderBreadcrumbs.isEmpty() || state.folderUri.isEmpty()) return
        val parentPath = state.folderBreadcrumbs.dropLast(1)
        val cached = repository.getCachedDirectoryEntries(state.folderUri, parentPath)
        if (cached != null) {
            applyInstantDirectorySnapshot(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = parentPath,
                subfolders = cached.subfolders,
                videos = cached.videos
            )
            return
        }
        viewModelScope.launch {
            loadDirectory(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = parentPath,
                knownDocumentId = null,
                autoResumeVideoId = "",
                replaceActiveQueue = false,
                forceRefresh = false
            )
        }
    }

    fun navigateToBreadcrumb(index: Int) {
        val state = _uiState.value
        if (state.folderUri.isEmpty()) return
        val targetPath = if (index < 0) emptyList() else state.folderBreadcrumbs.take(index + 1)
        val cached = repository.getCachedDirectoryEntries(state.folderUri, targetPath)
        if (cached != null) {
            applyInstantDirectorySnapshot(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = targetPath,
                subfolders = cached.subfolders,
                videos = cached.videos
            )
            return
        }
        viewModelScope.launch {
            loadDirectory(
                uriString = state.folderUri,
                rootName = state.rootFolderName,
                slot = state.activeStorageSlot,
                relativePath = targetPath,
                knownDocumentId = null,
                autoResumeVideoId = "",
                replaceActiveQueue = false,
                forceRefresh = false
            )
        }
    }

    private fun applyInstantDirectorySnapshot(
        uriString: String,
        rootName: String,
        slot: StorageSlot,
        relativePath: List<String>,
        subfolders: List<FolderEntry>,
        videos: List<VideoFileItem>
    ) {
        val displayTitle = relativePath.lastOrNull() ?: rootName
        val state = _uiState.value
        searchSortJob?.cancel()
        searchSortJob = viewModelScope.launch {
            val (sorted, filtered) = withContext(Dispatchers.Default) {
                val s = StorageRepository.sortItems(videos, state.sortOrder)
                val f = StorageRepository.filterBySubstring(s, state.searchQuery)
                s to f
            }
            _uiState.update {
                it.copy(
                    isScanning = false,
                    isAllFoldersMode = false,
                    activeStorageSlot = slot,
                    folderUri = uriString,
                    rootFolderName = rootName,
                    folderName = displayTitle,
                    folderBreadcrumbs = relativePath,
                    currentSubfolders = subfolders,
                    browsedVideos = sorted,
                    visibleVideos = filtered
                )
            }
        }
    }

    fun enableAllFoldersMode() {
        val state = _uiState.value
        val cached = repository.getCachedAllFolders(
            savedFolderUri = state.folderUri,
            selectedFolderIds = state.selectedAllFolderIds,
            usbFolderUri = state.usbFolderUri,
            sdFolderUri = state.sdFolderUri
        )
        viewModelScope.launch {
            prefs.savePlayAllFolders(true)
            if (cached != null) {
                _uiState.update {
                    it.copy(
                        isAllFoldersMode = true,
                        activeStorageSlot = StorageSlot.ALL,
                        folderBreadcrumbs = emptyList(),
                        currentSubfolders = emptyList(),
                        folderName = "Todas as Pastas"
                    )
                }
                applyLoadedPlaylist(cached, state.currentVideo?.id.orEmpty(), replaceActiveQueue = true)
            } else {
                loadAllFolders(state.folderUri, state.selectedAllFolderIds, state.currentVideo?.id.orEmpty(), forceRefresh = false)
            }
        }
    }

    fun openAllFoldersFilter() {
        val state = _uiState.value
        viewModelScope.launch {
            val discovered = repository.discoverSelectableFolders(
                savedRootUri = state.folderUri,
                usbFolderUri = state.usbFolderUri,
                sdFolderUri = state.sdFolderUri,
                activeSlot = state.activeStorageSlot
            )
            _uiState.update {
                it.copy(
                    selectableAllFolders = discovered,
                    isAllFilterDialogOpen = true
                )
            }
        }
    }

    fun closeAllFoldersFilter() {
        _uiState.update { it.copy(isAllFilterDialogOpen = false) }
    }

    fun applyAllFoldersSelection(selectedIds: Set<String>?) {
        val state = _uiState.value
        viewModelScope.launch {
            prefs.saveSelectedAllFolders(selectedIds)
            prefs.savePlayAllFolders(true)
            _uiState.update {
                it.copy(
                    selectedAllFolderIds = selectedIds,
                    isAllFilterDialogOpen = false
                )
            }
            loadAllFolders(state.folderUri, selectedIds, state.currentVideo?.id.orEmpty(), forceRefresh = false)
        }
    }

    fun openSettings() {
        _uiState.update { it.copy(isSettingsOpen = true) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(isSettingsOpen = false) }
    }

    fun setUiScaleLevel(level: UiScaleLevel) {
        _uiState.update { it.copy(uiScaleLevel = level) }
        viewModelScope.launch { prefs.saveUiScaleLevel(level) }
    }

    fun setColorTheme(theme: AppColorTheme) {
        _uiState.update { it.copy(colorTheme = theme) }
        viewModelScope.launch { prefs.saveColorTheme(theme) }
    }

    fun setStartOnBoot(enabled: Boolean) {
        _uiState.update { it.copy(startOnBoot = enabled) }
        viewModelScope.launch { prefs.saveStartOnBoot(enabled) }
    }

    fun checkForAppUpdate(manual: Boolean = false) {
        val current = _updateStatus.value
        if (current is UpdateStatus.Downloading) return
        val app = getApplication<Application>()
        if (!manual && !AppUpdateManager.isNetworkAvailable(app)) return

        updateJob?.cancel()
        updateJob = viewModelScope.launch {
            if (manual) {
                _updateStatus.value = UpdateStatus.Checking
            }
            val result = AppUpdateManager.checkForUpdate(app)
            if (manual || result is UpdateStatus.Available) {
                _updateStatus.value = result
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val app = getApplication<Application>()
        when (val current = _updateStatus.value) {
            is UpdateStatus.ReadyToInstall -> {
                if (!AppUpdateManager.canRequestPackageInstalls(app)) {
                    AppUpdateManager.openInstallPermissionSettings(app)
                    return
                }
                AppUpdateManager.launchApkInstaller(app, current.apkFile)
            }
            is UpdateStatus.Available -> {
                val info = current.info
                updateJob?.cancel()
                updateJob = viewModelScope.launch {
                    _updateStatus.value = UpdateStatus.Downloading(info, 0f)
                    val downloadResult = AppUpdateManager.downloadUpdate(app, info) { progress ->
                        _updateStatus.value = UpdateStatus.Downloading(info, progress)
                    }
                    downloadResult.onSuccess { apkFile ->
                        _updateStatus.value = UpdateStatus.ReadyToInstall(info, apkFile)
                        if (AppUpdateManager.canRequestPackageInstalls(app)) {
                            AppUpdateManager.launchApkInstaller(app, apkFile)
                        } else {
                            AppUpdateManager.openInstallPermissionSettings(app)
                        }
                    }.onFailure { err ->
                        _updateStatus.value = UpdateStatus.Error(
                            err.message ?: "Não foi possível baixar a atualização."
                        )
                    }
                }
            }
            else -> checkForAppUpdate(manual = true)
        }
    }

    fun dismissUpdateNotice() {
        if (_updateStatus.value !is UpdateStatus.Downloading) {
            _updateStatus.value = UpdateStatus.Idle
        }
    }

    /**
     * Único ponto onde o cache em memória é invalidado para reescanear o Pen Drive / armazenamento.
     */
    fun refreshCurrentFolder() {
        val state = _uiState.value
        repository.invalidateAllCaches()
        viewModelScope.launch {
            if (state.isAllFoldersMode) {
                loadAllFolders(state.folderUri, state.selectedAllFolderIds, state.currentVideo?.id.orEmpty(), forceRefresh = true)
            } else if (state.folderUri.isNotEmpty()) {
                loadDirectory(
                    uriString = state.folderUri,
                    rootName = state.rootFolderName,
                    slot = state.activeStorageSlot,
                    relativePath = state.folderBreadcrumbs,
                    knownDocumentId = null,
                    autoResumeVideoId = state.currentVideo?.id.orEmpty(),
                    replaceActiveQueue = false,
                    forceRefresh = true
                )
            }
        }
    }

    private suspend fun loadAllFolders(
        savedFolderUri: String,
        selectedFolderIds: Set<String>?,
        autoResumeVideoId: String,
        forceRefresh: Boolean
    ) {
        _uiState.update {
            it.copy(
                isScanning = true,
                isAllFoldersMode = true,
                activeStorageSlot = StorageSlot.ALL,
                folderBreadcrumbs = emptyList(),
                currentSubfolders = emptyList(),
                folderName = "Todas as Pastas"
            )
        }
        val state = _uiState.value
        val scanned = repository.scanAllFoldersCombined(
            savedFolderUri = savedFolderUri,
            selectedFolderIds = selectedFolderIds,
            usbFolderUri = state.usbFolderUri,
            sdFolderUri = state.sdFolderUri,
            forceRefresh = forceRefresh
        )
        applyLoadedPlaylist(scanned, autoResumeVideoId, replaceActiveQueue = true)
    }

    private suspend fun loadDirectory(
        uriString: String,
        rootName: String,
        slot: StorageSlot,
        relativePath: List<String>,
        knownDocumentId: String?,
        autoResumeVideoId: String,
        replaceActiveQueue: Boolean,
        forceRefresh: Boolean
    ) {
        val displayTitle = relativePath.lastOrNull() ?: rootName
        _uiState.update {
            it.copy(
                isScanning = true,
                isAllFoldersMode = false,
                activeStorageSlot = slot,
                folderUri = uriString,
                rootFolderName = rootName,
                folderName = displayTitle,
                folderBreadcrumbs = relativePath
            )
        }
        if (!forceRefresh) {
            // 1) Tenta exibir instantaneamente (<50ms) o índice persistido em disco antes de tocar no USB
            val diskSnapshot = repository.readDiskCachedDirectoryEntries(uriString, relativePath)
            if (diskSnapshot != null && (diskSnapshot.videos.isNotEmpty() || diskSnapshot.subfolders.isNotEmpty())) {
                _uiState.update { it.copy(currentSubfolders = diskSnapshot.subfolders) }
                applyLoadedPlaylist(diskSnapshot.videos, autoResumeVideoId, replaceActiveQueue = replaceActiveQueue)
                return
            }
        }
        val snapshot = repository.scanDirectoryEntries(
            rootUriString = uriString,
            relativePath = relativePath,
            knownDocumentId = knownDocumentId,
            forceRefresh = forceRefresh
        )
        _uiState.update { it.copy(currentSubfolders = snapshot.subfolders) }
        applyLoadedPlaylist(snapshot.videos, autoResumeVideoId, replaceActiveQueue = replaceActiveQueue)
    }

    private suspend fun applyLoadedPlaylist(
        scanned: List<VideoFileItem>,
        autoResumeVideoId: String,
        replaceActiveQueue: Boolean
    ) {
        searchSortJob?.cancel()
        val sortOrder = _uiState.value.sortOrder
        val searchQuery = _uiState.value.searchQuery
        val (sorted, filtered) = withContext(Dispatchers.Default) {
            val s = StorageRepository.sortItems(scanned, sortOrder)
            val f = StorageRepository.filterBySubstring(s, searchQuery)
            s to f
        }

        if (!replaceActiveQueue && _uiState.value.currentVideo != null) {
            _uiState.update {
                it.copy(
                    browsedVideos = sorted,
                    visibleVideos = filtered,
                    isScanning = false
                )
            }
            return
        }

        val engine = service?.engine
        val activeUri = if (engine?.hasActiveMedia() == true) engine.currentMediaUri else null

        // Se o serviço já estiver reproduzindo um vídeo (ou retomando o último vídeo salvo),
        // apenas sincroniza a fila em segundo plano sem reiniciar do 00:00
        if (activeUri != null) {
            val runningMatch = sorted.firstOrNull { it.uri == activeUri || it.id == savedResumeVideoId }
            val existingCurrent = _uiState.value.currentVideo
            val target = runningMatch ?: existingCurrent ?: sorted.firstOrNull()
            val idx = if (target != null) sorted.indexOfFirst { it.id == target.id || it.uri == target.uri } else -1
            if (engine != null) {
                _playbackProgress.value = PlaybackProgressState(
                    positionMs = engine.getPositionMs(),
                    durationMs = engine.getDurationMs()
                )
            }
            _uiState.update {
                it.copy(
                    allVideos = sorted,
                    browsedVideos = sorted,
                    visibleVideos = filtered,
                    currentVideo = target,
                    currentIndexInFolder = idx,
                    isPlaying = engine?.isPlaying() == true,
                    isScanning = false
                )
            }
            return
        }

        shuffleBackStack.clear()
        val existingCurrent = _uiState.value.currentVideo
        val target = sorted.firstOrNull { it.id == autoResumeVideoId || (existingCurrent != null && it.uri == existingCurrent.uri) }
            ?: existingCurrent
            ?: sorted.firstOrNull()
        val idx = if (target != null) sorted.indexOfFirst { it.id == target.id || it.uri == target.uri } else -1

        _uiState.update {
            it.copy(
                allVideos = sorted,
                browsedVideos = sorted,
                visibleVideos = filtered,
                currentVideo = target,
                currentIndexInFolder = idx,
                isScanning = false
            )
        }
        if (target != null && service != null) {
            val resumeMs = if (target.id == savedResumeVideoId || target.uri == existingCurrent?.uri) savedResumePositionMs else 0L
            playVideo(target, resumePositionMs = resumeMs, forceRestart = false)
        }
    }

    private fun isSameVideoQueue(a: List<VideoFileItem>, b: List<VideoFileItem>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].id != b[i].id) return false
        }
        return true
    }

    fun playVideoFromList(item: VideoFileItem) {
        val state = _uiState.value
        val currentBrowsed = state.browsedVideos
        val switchingQueue = !isSameVideoQueue(currentBrowsed, state.allVideos)
        if (switchingQueue) {
            shuffleBackStack.clear()
        } else if (state.playbackMode == PlaybackMode.SHUFFLE) {
            val prevId = state.currentVideo?.id
            if (prevId != null && prevId != item.id) {
                pushShuffleHistory(prevId)
            }
        }
        // Registra a pasta/subpasta/origem exata da fila que o usuário acabou de iniciar
        activeQueueRootUri = state.folderUri
        activeQueueRootName = state.rootFolderName
        activeQueueRelativePath = if (state.isAllFoldersMode) emptyList() else state.folderBreadcrumbs
        activeQueueStorageSlot = state.activeStorageSlot
        activeQueueIsAllMode = state.isAllFoldersMode

        val idx = currentBrowsed.indexOfFirst { it.id == item.id }
        if (idx >= 0) {
            _uiState.update { it.copy(allVideos = currentBrowsed, currentIndexInFolder = idx) }
        }
        val isSameRunning = service?.engine?.hasActiveMediaFor(item.uri) == true
        playVideo(item, resumePositionMs = 0L, forceRestart = !isSameRunning)
    }

    private fun pushShuffleHistory(videoId: String) {
        shuffleBackStack.addLast(videoId)
        while (shuffleBackStack.size > 200) {
            shuffleBackStack.removeFirst()
        }
    }

    fun playVideo(
        item: VideoFileItem,
        resumePositionMs: Long = 0L,
        forceRestart: Boolean = true
    ) {
        val svc = service ?: return
        if (!svc.audioFocus.requestFocus()) return
        val idx = _uiState.value.allVideos.indexOfFirst { it.id == item.id }

        if (!forceRestart && svc.engine.hasActiveMediaFor(item.uri)) {
            _playbackProgress.value = PlaybackProgressState(
                positionMs = svc.engine.getPositionMs(),
                durationMs = svc.engine.getDurationMs()
            )
            _uiState.update {
                it.copy(
                    currentVideo = item,
                    currentIndexInFolder = idx
                )
            }
            svc.engine.playUri(item.uri, startPositionMs = resumePositionMs, forceRestart = false)
            svc.engine.applyAspectRatio(_uiState.value.aspectRatio)
            svc.updateNotification(item.name, true)
            return
        }

        val prevState = _uiState.value
        val initialDurationMs = if (prevState.currentVideo?.id == item.id) _playbackProgress.value.durationMs else 0L
        savedResumeVideoId = item.id
        savedResumePositionMs = resumePositionMs
        _playbackProgress.value = PlaybackProgressState(
            positionMs = resumePositionMs,
            durationMs = initialDurationMs
        )
        _uiState.update {
            it.copy(
                currentVideo = item,
                currentIndexInFolder = idx
            )
        }
        svc.engine.applyAspectRatio(_uiState.value.aspectRatio)
        svc.engine.playUri(item.uri, startPositionMs = resumePositionMs, forceRestart = forceRestart)
        svc.updateNotification(item.name, true)
        viewModelScope.launch(Dispatchers.IO) {
            saveCurrentSnapshotSync(item, resumePositionMs, initialDurationMs, commitImmediately = false)
            prefs.saveLastVideoId(item.id)
            prefs.saveLastPositionMs(resumePositionMs)
        }
    }

    fun togglePlayPause() {
        val svc = service ?: return
        if (svc.engine.isPlaying()) {
            persistPlaybackPosition(commitImmediately = false)
        } else {
            if (!svc.audioFocus.requestFocus()) return
        }
        svc.engine.togglePlayPause()
    }

    fun playNext() {
        val state = _uiState.value
        val list = state.allVideos
        if (list.isEmpty()) return
        val currentIdx = state.currentIndexInFolder.coerceAtLeast(0)
        val currentId = state.currentVideo?.id
        val nextItem = when (state.playbackMode) {
            PlaybackMode.REPEAT_ONE -> list[currentIdx]
            PlaybackMode.SHUFFLE -> {
                if (list.size == 1) {
                    list[0]
                } else {
                    if (currentId != null) pushShuffleHistory(currentId)
                    val recentIds = shuffleBackStack.takeLast(list.size - 1).toMutableSet()
                    if (currentId != null) recentIds.add(currentId)
                    val unplayedPool = list.filter { it.id !in recentIds }
                    val pool = if (unplayedPool.isNotEmpty()) {
                        unplayedPool
                    } else {
                        list.filter { it.id != currentId }.ifEmpty { list }
                    }
                    pool[Random.nextInt(pool.size)]
                }
            }
            PlaybackMode.SEQUENTIAL -> list[(currentIdx + 1) % list.size]
        }
        playVideo(nextItem, resumePositionMs = 0L, forceRestart = true)
    }

    fun playPrevious() {
        val state = _uiState.value
        val list = state.allVideos
        if (list.isEmpty()) return

        if (state.playbackMode == PlaybackMode.SHUFFLE) {
            val currentId = state.currentVideo?.id
            val byId = list.associateBy { it.id }
            while (shuffleBackStack.isNotEmpty()) {
                val prevId = shuffleBackStack.removeLast()
                val match = byId[prevId]
                if (match != null && match.id != currentId) {
                    playVideo(match, resumePositionMs = 0L, forceRestart = true)
                    return
                }
            }
        }

        val currentIdx = state.currentIndexInFolder.coerceAtLeast(0)
        val prevIdx = (currentIdx - 1 + list.size) % list.size
        playVideo(list[prevIdx], resumePositionMs = 0L, forceRestart = true)
    }

    fun seekTo(positionMs: Long) {
        service?.engine?.seekTo(positionMs)
        savedResumePositionMs = positionMs
        _playbackProgress.update { it.copy(positionMs = positionMs) }
    }

    fun cyclePlaybackMode() {
        val next = _uiState.value.playbackMode.next()
        if (next != PlaybackMode.SHUFFLE) {
            shuffleBackStack.clear()
        }
        _uiState.update { it.copy(playbackMode = next) }
        viewModelScope.launch(Dispatchers.IO) { prefs.savePlaybackMode(next) }
    }

    fun cycleAspectRatio() {
        val next = _uiState.value.aspectRatio.next()
        _uiState.update { it.copy(aspectRatio = next) }
        service?.engine?.applyAspectRatio(next)
        viewModelScope.launch(Dispatchers.IO) { prefs.saveAspectRatio(next) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        val browsed = _uiState.value.browsedVideos
        searchSortJob?.cancel()
        searchSortJob = viewModelScope.launch {
            val filtered = withContext(Dispatchers.Default) {
                StorageRepository.filterBySubstring(browsed, query)
            }
            _uiState.update { state ->
                if (state.searchQuery == query) state.copy(visibleVideos = filtered) else state
            }
        }
    }

    fun cycleSortOrder() {
        val state = _uiState.value
        val next = state.sortOrder.next()
        _uiState.update { it.copy(sortOrder = next) }
        searchSortJob?.cancel()
        searchSortJob = viewModelScope.launch {
            val (sortedBrowsed, sortedQueue, filtered, newIndex) = withContext(Dispatchers.Default) {
                val sb = StorageRepository.sortItems(state.browsedVideos, next)
                val sq = StorageRepository.sortItems(state.allVideos, next)
                val fl = StorageRepository.filterBySubstring(sb, state.searchQuery)
                val idx = state.currentVideo?.let { cur -> sq.indexOfFirst { it.id == cur.id } } ?: -1
                SortResult(sb, sq, fl, idx)
            }
            _uiState.update {
                it.copy(
                    allVideos = sortedQueue,
                    browsedVideos = sortedBrowsed,
                    visibleVideos = filtered,
                    currentIndexInFolder = newIndex
                )
            }
            withContext(Dispatchers.IO) { prefs.saveSortOrder(next) }
        }
    }

    private data class SortResult(
        val sortedBrowsed: List<VideoFileItem>,
        val sortedQueue: List<VideoFileItem>,
        val filtered: List<VideoFileItem>,
        val newIndex: Int
    )

    fun setSplitScreen(enabled: Boolean) {
        _uiState.update { it.copy(isSplitScreen = enabled) }
    }

    fun setInPipMode(inPip: Boolean) {
        _uiState.update { it.copy(isInPipMode = inPip, isSplitScreen = if (inPip) false else it.isSplitScreen) }
    }

    fun requestDelete(item: VideoFileItem) {
        _uiState.update { it.copy(pendingDeleteItem = item) }
    }

    fun cancelDelete() {
        _uiState.update { it.copy(pendingDeleteItem = null) }
    }

    fun confirmDelete() {
        val target = _uiState.value.pendingDeleteItem ?: return
        viewModelScope.launch {
            val deleted = repository.deleteVideo(target)
            _uiState.update { it.copy(pendingDeleteItem = null) }
            if (deleted) {
                val state = _uiState.value
                val wasCurrent = state.currentVideo?.id == target.id
                val (remainingQueue, remainingBrowsed, filtered, nextCurrent, newIdx) = withContext(Dispatchers.Default) {
                    val rq = state.allVideos.filterNot { it.id == target.id }
                    val rb = state.browsedVideos.filterNot { it.id == target.id }
                    val fl = StorageRepository.filterBySubstring(rb, state.searchQuery)
                    val nc = if (wasCurrent) rq.firstOrNull() else state.currentVideo
                    val idx = nc?.let { c -> rq.indexOfFirst { it.id == c.id } } ?: -1
                    DeleteResult(rq, rb, fl, nc, idx)
                }
                _uiState.update {
                    it.copy(
                        allVideos = remainingQueue,
                        browsedVideos = remainingBrowsed,
                        visibleVideos = filtered,
                        currentVideo = nextCurrent,
                        currentIndexInFolder = newIdx
                    )
                }
                if (wasCurrent && nextCurrent != null) {
                    playVideo(nextCurrent, resumePositionMs = 0L, forceRestart = true)
                }
            }
        }
    }

    private data class DeleteResult(
        val remainingQueue: List<VideoFileItem>,
        val remainingBrowsed: List<VideoFileItem>,
        val filtered: List<VideoFileItem>,
        val nextCurrent: VideoFileItem?,
        val newIndex: Int
    )
}
`,
  },
];
