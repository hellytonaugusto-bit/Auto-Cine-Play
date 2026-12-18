package com.autocine.player.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.autocine.player.BuildConfig
import com.autocine.player.data.FolderEntry
import com.autocine.player.data.StorageRepository
import com.autocine.player.data.StorageSlot
import com.autocine.player.data.VideoFileItem
import com.autocine.player.ui.theme.AppColorTheme
import com.autocine.player.ui.theme.LocalAutoCinePalette
import com.autocine.player.ui.theme.UiScaleLevel
import com.autocine.player.update.UpdateStatus
import com.autocine.player.viewmodel.PlayerUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections
import kotlin.math.roundToInt

private val ThumbWidthDp = 96.dp
private val ThumbHeightDp = 54.dp
private val ThumbShape10 = RoundedCornerShape(10.dp)
private val RowShape14 = RoundedCornerShape(14.dp)
private val IconBoxShape12 = RoundedCornerShape(12.dp)
private val SubfolderCardBg = Color(0xFF111827)
private val SubtleBorderColor = Color(0x1FFFFFFF)
private val DividerColor = Color(0x14FFFFFF)

private fun formatTwoDigits(value: Int): String = if (value < 10) "0$value" else value.toString()

/**
 * Cache de miniaturas limitado em KB a ~10% da memória máxima da JVM
 * (entre 4 MB e 24 MB), evitando OOM em centrais 32-bit com pouca RAM.
 */
private object VideoThumbnailMemoryCache {
    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(16 * 1024)
    private val cacheSizeKb = (maxMemoryKb / 10).coerceIn(4 * 1024, 24 * 1024)

    class Entry(val image: ImageBitmap, val sizeKb: Int)

    private val cache = object : LruCache<String, Entry>(cacheSizeKb) {
        override fun sizeOf(key: String, value: Entry): Int = value.sizeKb.coerceAtLeast(1)
    }
    private val failedKeys = Collections.synchronizedSet(HashSet<String>())
    // 1 decodificação por vez evita disputar decoders HW com a libVLC e saturação do USB 2.0
    val decodeSemaphore = Semaphore(1)

    fun get(key: String): ImageBitmap? = cache.get(key)?.image
    fun hasFailed(key: String): Boolean = failedKeys.contains(key)
    fun put(key: String, bitmap: ImageBitmap, sizeKb: Int) {
        cache.put(key, Entry(bitmap, sizeKb))
    }
    fun markFailed(key: String) {
        if (failedKeys.size > 300) failedKeys.clear()
        failedKeys.add(key)
    }
    fun trimToHalf() {
        cache.trimToSize(cacheSizeKb / 2)
    }
    fun clear() {
        cache.evictAll()
    }
}

fun trimVideoThumbnailCache() {
    VideoThumbnailMemoryCache.trimToHalf()
}

fun clearVideoThumbnailCache() {
    VideoThumbnailMemoryCache.clear()
}

@Composable
private fun VideoListThumbnail(
    item: VideoFileItem,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isListScrolling: Boolean
) {
    val palette = LocalAutoCinePalette.current
    val context = LocalContext.current
    val density = LocalDensity.current
    // Calcula exatamente a resolução em pixels exibida na lista (evita alocar frames 720p/1080p na RAM)
    val targetWidthPx = remember(density) {
        with(density) { ThumbWidthDp.toPx().roundToInt().coerceIn(96, 192) }
    }
    val targetHeightPx = remember(density) {
        with(density) { ThumbHeightDp.toPx().roundToInt().coerceIn(54, 108) }
    }
    var bitmap by remember(item.id) { mutableStateOf(VideoThumbnailMemoryCache.get(item.id)) }

    // Só decodifica miniaturas quando a lista está parada (isListScrolling == false):
    // garante rolagem 100% fluida em 60fps mesmo em centrais 32-bit com Pen Drive USB 2.0.
    LaunchedEffect(item.id, isListScrolling, targetWidthPx, targetHeightPx) {
        if (!isListScrolling && bitmap == null && !VideoThumbnailMemoryCache.hasFailed(item.id)) {
            delay(100L)
            val loaded = withContext(Dispatchers.IO) {
                ensureActive()
                VideoThumbnailMemoryCache.decodeSemaphore.withPermit {
                    ensureActive()
                    VideoThumbnailMemoryCache.get(item.id)?.let { return@withPermit it to 0 }
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, item.uri)
                        ensureActive()
                        val rawFrame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(
                                1_500_000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                targetWidthPx,
                                targetHeightPx
                            )
                        } else {
                            retriever.getFrameAtTime(
                                1_500_000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                            )?.let { full ->
                                val scaled = Bitmap.createScaledBitmap(full, targetWidthPx, targetHeightPx, true)
                                if (scaled != full) full.recycle()
                                scaled
                            }
                        }
                        if (rawFrame == null) {
                            null
                        } else {
                            // Converte para RGB_565 (2 bytes/px em vez de 4 bytes/px = metade da RAM)
                            val compact = if (rawFrame.config != Bitmap.Config.RGB_565) {
                                rawFrame.copy(Bitmap.Config.RGB_565, false)?.also {
                                    rawFrame.recycle()
                                } ?: rawFrame
                            } else {
                                rawFrame
                            }
                            val sizeKb = (compact.allocationByteCount / 1024).coerceAtLeast(1)
                            compact.asImageBitmap() to sizeKb
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }
            if (loaded != null) {
                val (image, sizeKb) = loaded
                if (sizeKb > 0) {
                    VideoThumbnailMemoryCache.put(item.id, image, sizeKb)
                }
                bitmap = image
            } else {
                VideoThumbnailMemoryCache.markFailed(item.id)
            }
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(ThumbWidthDp)
            .height(ThumbHeightDp)
            .clip(ThumbShape10)
            .background(Color(0xFF0F172A))
            .border(
                width = if (isCurrent) 2.dp else 1.dp,
                color = if (isCurrent) palette.accent else SubtleBorderColor,
                shape = ThumbShape10
            )
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Miniatura de ${item.name}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = VideonIcons.Movie,
                contentDescription = null,
                tint = Color(0xFF475569),
                modifier = Modifier.size(24.dp)
            )
        }

        if (isCurrent) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x59000000))
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(palette.accent)
                ) {
                    Icon(
                        imageVector = if (isPlaying) VideonIcons.Pause else VideonIcons.PlayArrow,
                        contentDescription = null,
                        tint = palette.onAccent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun SplitScreenLeftPane(
    isPlaying: Boolean,
    activeStorageSlot: StorageSlot,
    hasCustomAllFilter: Boolean,
    videoSurface: @Composable () -> Unit,
    onExpandVideo: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onEnterPip: () -> Unit,
    onSelectStorageSlot: (StorageSlot) -> Unit,
    onOpenAllFilter: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAutoCinePalette.current

    Column(
        modifier = modifier
            .background(Color(0xFF0C1018), RoundedCornerShape(18.dp))
            .padding(12.dp)
    ) {
        // Quadro do vídeo minimizado (toque para expandir instantaneamente para tela cheia)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .clickable { onExpandVideo() }
        ) {
            videoSurface()
        }

        Spacer(Modifier.height(12.dp))

        // Conteúdo abaixo do vídeo com rolagem vertical para nunca cortar em telas menores
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            // Controles principais: Anterior, Play/Pause, Próximo, PiP
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    onClick = onPrev,
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF1A2234),
                    border = BorderStroke(1.dp, Color(0x1FFFFFFF)),
                    modifier = Modifier.weight(1f).height(58.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            VideonIcons.SkipPrevious,
                            contentDescription = "Anterior",
                            tint = Color.White,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                }

                Surface(
                    onClick = onTogglePlayPause,
                    shape = RoundedCornerShape(14.dp),
                    color = palette.accent,
                    modifier = Modifier.weight(1.35f).height(58.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (isPlaying) VideonIcons.Pause else VideonIcons.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = palette.onAccent,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }

                Surface(
                    onClick = onNext,
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF1A2234),
                    border = BorderStroke(1.dp, Color(0x1FFFFFFF)),
                    modifier = Modifier.weight(1f).height(58.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            VideonIcons.SkipNext,
                            contentDescription = "Próximo",
                            tint = Color.White,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                }

                Surface(
                    onClick = onEnterPip,
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF1A2234),
                    border = BorderStroke(1.dp, Color(0x1FFFFFFF)),
                    modifier = Modifier.width(56.dp).height(58.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            VideonIcons.PictureInPictureAlt,
                            contentDescription = "PiP",
                            tint = palette.accent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }

            HorizontalDivider(color = Color(0x18FFFFFF))

            // Seção Armazenamento: Todas (+ filtro), Pen Drive, Cartão SD, Interna
            Text(
                text = "Armazenamento",
                color = Color(0xFFCBD5E1),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )

            // Linha 1: Todas + Botão Filtro | Pen Drive
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    StorageOptionButton(
                        label = "Todas",
                        icon = VideonIcons.Layers,
                        selected = activeStorageSlot == StorageSlot.ALL,
                        onClick = { onSelectStorageSlot(StorageSlot.ALL) },
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        onClick = onOpenAllFilter,
                        shape = RoundedCornerShape(14.dp),
                        color = if (hasCustomAllFilter) palette.accentContainer else Color(0xFF1A2234),
                        border = BorderStroke(
                            1.dp,
                            if (hasCustomAllFilter) palette.accent else Color(0x26FFFFFF)
                        ),
                        modifier = Modifier.width(46.dp).height(54.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                VideonIcons.Tune,
                                contentDescription = "Escolher pastas de Todas",
                                tint = if (hasCustomAllFilter) Color.White else palette.accent,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }

                StorageOptionButton(
                    label = "Pen Drive",
                    icon = VideonIcons.Usb,
                    selected = activeStorageSlot == StorageSlot.USB,
                    onClick = { onSelectStorageSlot(StorageSlot.USB) },
                    modifier = Modifier.weight(1f)
                )
            }

            // Linha 2: Cartão SD | Interna
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                StorageOptionButton(
                    label = "Cartão SD",
                    icon = VideonIcons.SdCard,
                    selected = activeStorageSlot == StorageSlot.SD_CARD,
                    onClick = { onSelectStorageSlot(StorageSlot.SD_CARD) },
                    modifier = Modifier.weight(1f)
                )

                StorageOptionButton(
                    label = "Interna",
                    icon = VideonIcons.Storage,
                    selected = activeStorageSlot == StorageSlot.INTERNAL,
                    onClick = { onSelectStorageSlot(StorageSlot.INTERNAL) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun StorageOptionButton(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAutoCinePalette.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) palette.accentDark else Color(0xFF1A2234),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) palette.accent else Color(0x26FFFFFF)
        ),
        modifier = modifier.height(54.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) Color.White else palette.accent,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SplitScreenFileList(
    state: PlayerUiState,
    updateStatusFlow: StateFlow<UpdateStatus>,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onDismissUpdate: () -> Unit,
    onSelectVideo: (VideoFileItem) -> Unit,
    onOpenSubfolder: (FolderEntry) -> Unit,
    onNavigateUp: () -> Unit,
    onNavigateBreadcrumb: (Int) -> Unit,
    onOpenAllFilter: () -> Unit,
    onDismissAllFilter: () -> Unit,
    onApplyAllFilter: (Set<String>?) -> Unit,
    onOpenSettings: () -> Unit,
    onDismissSettings: () -> Unit,
    onSelectUiScale: (UiScaleLevel) -> Unit,
    onSelectColorTheme: (AppColorTheme) -> Unit,
    onToggleStartOnBoot: (Boolean) -> Unit,
    onSearchChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onCycleSort: () -> Unit,
    onRequestDelete: (VideoFileItem) -> Unit,
    onConfirmDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAutoCinePalette.current
    val listState = rememberLazyListState()
    val isListScrolling by remember { derivedStateOf { listState.isScrollInProgress } }

    val hasSearchQuery by remember(state.searchQuery) {
        derivedStateOf { state.searchQuery.isNotEmpty() }
    }

    val filteredSubfolders: List<FolderEntry> by remember(state.currentSubfolders, state.searchQuery, state.isAllFoldersMode) {
        derivedStateOf<List<FolderEntry>> {
            if (state.isAllFoldersMode || state.currentSubfolders.isEmpty()) {
                emptyList<FolderEntry>()
            } else {
                val q = StorageRepository.normalizeForSearch(state.searchQuery)
                if (q.isEmpty()) state.currentSubfolders
                else state.currentSubfolders.filter { it.normalizedName.contains(q) }
            }
        }
    }

    val showSubfoldersSection by remember(filteredSubfolders) {
        derivedStateOf { filteredSubfolders.isNotEmpty() }
    }

    val activeVideoIndex by remember(state.currentVideo?.id, state.visibleVideos) {
        derivedStateOf {
            val activeId = state.currentVideo?.id ?: return@derivedStateOf -1
            state.visibleVideos.indexOfFirst { it.id == activeId }
        }
    }

    val subtitleText by remember(filteredSubfolders.size, state.visibleVideos.size, state.browsedVideos.size, hasSearchQuery) {
        derivedStateOf {
            buildString(32) {
                if (filteredSubfolders.isNotEmpty()) {
                    append(filteredSubfolders.size).append(" subpastas · ")
                }
                append(state.visibleVideos.size)
                if (hasSearchQuery && state.visibleVideos.size != state.browsedVideos.size) {
                    append('/').append(state.browsedVideos.size)
                }
                append(" vídeos")
            }
        }
    }

    LaunchedEffect(activeVideoIndex, filteredSubfolders.size) {
        if (activeVideoIndex >= 0) {
            listState.animateScrollToItem(activeVideoIndex + filteredSubfolders.size)
        }
    }

    Column(
        modifier = modifier
            .background(Color(0xFF0A0D14))
            .padding(14.dp)
    ) {
        // Banner discreto e isolado de atualização disponível (só aparece quando há nova versão no GitHub)
        UpdateAvailableBanner(
            updateStatusFlow = updateStatusFlow,
            onInstallUpdate = onInstallUpdate,
            onDismissUpdate = onDismissUpdate
        )

        // Cabeçalho da pasta + Filtrar (modo Todas) + Ordenar + Atualizar + Configurações (engrenagem)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.folderName,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitleText,
                    color = Color(0xFF94A3B8),
                    fontSize = 14.sp
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state.isAllFoldersMode) {
                    Surface(
                        onClick = onOpenAllFilter,
                        shape = RoundedCornerShape(12.dp),
                        color = palette.accentContainer
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)
                        ) {
                            Icon(VideonIcons.Tune, contentDescription = "Filtrar Pastas", tint = Color.White, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Filtrar", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Surface(
                    onClick = onCycleSort,
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1E293B)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)
                    ) {
                        Icon(VideonIcons.SortByAlpha, contentDescription = "Ordenar", tint = palette.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(state.sortOrder.label, color = Color.White, fontSize = 14.sp)
                    }
                }
                Surface(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1E293B)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)
                    ) {
                        Icon(VideonIcons.Refresh, contentDescription = "Atualizar", tint = palette.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Atualizar", color = Color.White, fontSize = 14.sp)
                    }
                }
                Surface(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1E293B),
                    border = BorderStroke(1.dp, Color(0x26FFFFFF)),
                    modifier = Modifier.size(46.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            VideonIcons.Settings,
                            contentDescription = "Configurações",
                            tint = palette.accent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }

        // Barra de Breadcrumbs + botão Voltar fixo quando dentro de subpastas
        if (!state.isAllFoldersMode && state.folderBreadcrumbs.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    onClick = onNavigateUp,
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF1E293B)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(VideonIcons.ArrowBack, contentDescription = "Voltar", tint = palette.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Voltar", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Spacer(Modifier.width(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                ) {
                    Text(
                        text = state.rootFolderName,
                        color = Color(0xFF94A3B8),
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clickable { onNavigateBreadcrumb(-1) }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                    )
                    state.folderBreadcrumbs.forEachIndexed { idx, segment ->
                        Icon(VideonIcons.ChevronRight, contentDescription = null, tint = Color(0xFF64748B), modifier = Modifier.size(18.dp))
                        val isLast = idx == state.folderBreadcrumbs.lastIndex
                        Text(
                            text = segment,
                            color = if (isLast) palette.accent else Color(0xFFCBD5E1),
                            fontSize = 14.sp,
                            fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier
                                .clickable { onNavigateBreadcrumb(idx) }
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Campo de Busca Parcial (ignora maiúsculas/minúsculas e acentos) com botão visível "Limpar"
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("Pesquisar vídeo (ex: gode, forro)...") },
            leadingIcon = { Icon(VideonIcons.Search, contentDescription = null, tint = palette.accent) },
            trailingIcon = {
                if (hasSearchQuery) {
                    val onClearSearch = remember(onSearchChange) { { onSearchChange("") } }
                    Surface(
                        onClick = onClearSearch,
                        shape = ThumbShape10,
                        color = palette.accentSoft,
                        border = BorderStroke(1.dp, palette.accent),
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text(
                            text = "Limpar",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = palette.accent,
                unfocusedBorderColor = Color(0x33FFFFFF),
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                cursorColor = palette.accent
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(10.dp))

        val activeVideoId = state.currentVideo?.id
        val showFolderOrigin = state.isAllFoldersMode

        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            // Cards grandes de Subpastas acima da lista de vídeos
            if (showSubfoldersSection) {
                items(
                    items = filteredSubfolders,
                    key = { "sub_${it.id}" },
                    contentType = { "subfolder" }
                ) { sub ->
                    SubfolderListRow(
                        sub = sub,
                        onOpenSubfolder = onOpenSubfolder
                    )
                }
            }

            itemsIndexed(
                items = state.visibleVideos,
                key = { _, item -> item.id },
                contentType = { _, _ -> "video" }
            ) { index, item ->
                val isCurrent = item.id == activeVideoId
                VideoListRow(
                    index = index,
                    item = item,
                    isCurrent = isCurrent,
                    isPlayingCurrent = isCurrent && state.isPlaying,
                    isListScrolling = isListScrolling,
                    showFolderOrigin = showFolderOrigin,
                    onSelectVideo = onSelectVideo,
                    onRequestDelete = onRequestDelete
                )
            }
        }
    }

    // Modal de Configurações (Tamanho da Interface + Tema de Cores + Inicialização Automática + Auto-Update)
    if (state.isSettingsOpen) {
        SettingsDialog(
            currentScale = state.uiScaleLevel,
            currentTheme = state.colorTheme,
            startOnBoot = state.startOnBoot,
            updateStatusFlow = updateStatusFlow,
            onCheckUpdate = onCheckUpdate,
            onInstallUpdate = onInstallUpdate,
            onSelectScale = onSelectUiScale,
            onSelectTheme = onSelectColorTheme,
            onToggleStartOnBoot = onToggleStartOnBoot,
            onDismiss = onDismissSettings
        )
    }

    // Diálogo manual de seleção de pastas para o modo "Todas"
    if (state.isAllFilterDialogOpen) {
        AllFoldersFilterDialog(
            folders = state.selectableAllFolders,
            initialSelectedIds = state.selectedAllFolderIds,
            onDismiss = onDismissAllFilter,
            onApply = onApplyAllFilter
        )
    }

    // Janela de confirmação de exclusão direta
    val toDelete = state.pendingDeleteItem
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = onCancelDelete,
            title = { Text("Excluir arquivo?") },
            text = { Text("Deseja apagar permanentemente \"${toDelete.name}\" do armazenamento?") },
            confirmButton = {
                Button(
                    onClick = onConfirmDelete,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFEF4444),
                        contentColor = Color.White
                    )
                ) {
                    Text("Excluir")
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelDelete) {
                    Text("Cancelar", color = Color(0xFFCBD5E1))
                }
            }
        )
    }
}

@Composable
private fun SubfolderListRow(
    sub: FolderEntry,
    onOpenSubfolder: (FolderEntry) -> Unit
) {
    val palette = LocalAutoCinePalette.current
    val onClick = remember(sub.id, onOpenSubfolder) { { onOpenSubfolder(sub) } }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RowShape14)
            .background(SubfolderCardBg)
            .border(1.dp, SubtleBorderColor, RowShape14)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(IconBoxShape12)
                .background(palette.accentSoft)
        ) {
            Icon(VideonIcons.Folder, contentDescription = null, tint = palette.accent, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = sub.name,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (sub.videoCount > 0) "${sub.videoCount} vídeos · Toque para abrir" else "Pasta · Toque para abrir",
                color = Color(0xFF94A3B8),
                fontSize = 13.sp
            )
        }
        Icon(VideonIcons.ChevronRight, contentDescription = null, tint = palette.accent, modifier = Modifier.size(28.dp))
    }
}

@Composable
private fun VideoListRow(
    index: Int,
    item: VideoFileItem,
    isCurrent: Boolean,
    isPlayingCurrent: Boolean,
    isListScrolling: Boolean,
    showFolderOrigin: Boolean,
    onSelectVideo: (VideoFileItem) -> Unit,
    onRequestDelete: (VideoFileItem) -> Unit
) {
    val palette = LocalAutoCinePalette.current
    val onRowClick = remember(item.id, onSelectVideo) { { onSelectVideo(item) } }
    val onDeleteClick = remember(item.id, onRequestDelete) { { onRequestDelete(item) } }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isCurrent) palette.accentSoft else Color.Transparent, RowShape14)
                .clickable(onClick = onRowClick)
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Text(
                text = formatTwoDigits(index + 1),
                color = if (isCurrent) palette.accent else Color(0xFF64748B),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.width(30.dp)
            )
            Spacer(Modifier.width(8.dp))
            VideoListThumbnail(
                item = item,
                isCurrent = isCurrent,
                isPlaying = isPlayingCurrent,
                isListScrolling = isListScrolling
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    color = if (isCurrent) Color.White else Color(0xFFE2E8F0),
                    fontSize = 16.sp,
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showFolderOrigin && item.folderName.isNotEmpty()) {
                    Text(
                        text = item.folderName,
                        color = palette.accent,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = onDeleteClick, modifier = Modifier.size(52.dp)) {
                Icon(
                    VideonIcons.Delete,
                    contentDescription = "Excluir ${item.name}",
                    tint = Color(0xFF94A3B8)
                )
            }
        }
        HorizontalDivider(color = DividerColor)
    }
}

@Composable
private fun UpdateAvailableBanner(
    updateStatusFlow: StateFlow<UpdateStatus>,
    onInstallUpdate: () -> Unit,
    onDismissUpdate: () -> Unit
) {
    val palette = LocalAutoCinePalette.current
    val status by updateStatusFlow.collectAsState()

    when (val s = status) {
        is UpdateStatus.Available -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.accentSoft,
                border = BorderStroke(1.dp, palette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Icon(
                        imageVector = VideonIcons.Download,
                        contentDescription = "Atualização",
                        tint = palette.accent,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Nova versão VIDEON v${s.info.versionName} disponível",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = s.info.notes,
                            color = Color(0xFFCBD5E1),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onDismissUpdate) {
                        Text("Depois", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    }
                    Button(
                        onClick = onInstallUpdate,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        )
                    ) {
                        Text("Atualizar", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        is UpdateStatus.Downloading -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF151E2E),
                border = BorderStroke(1.dp, palette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = "Baixando VIDEON v${s.info.versionName} (${(s.progress * 100f).roundToInt()}%)...",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { s.progress.coerceIn(0f, 1f) },
                        color = palette.accent,
                        trackColor = Color(0x33FFFFFF),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                }
            }
        }
        is UpdateStatus.ReadyToInstall -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF064E3B),
                border = BorderStroke(1.dp, Color(0xFF34D399)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "VIDEON v${s.info.versionName} baixado e pronto para instalar",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onInstallUpdate,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF34D399),
                            contentColor = Color(0xFF042016)
                        )
                    ) {
                        Text("Instalar", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun SettingsDialog(
    currentScale: UiScaleLevel,
    currentTheme: AppColorTheme,
    startOnBoot: Boolean,
    updateStatusFlow: StateFlow<UpdateStatus>,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onSelectScale: (UiScaleLevel) -> Unit,
    onSelectTheme: (AppColorTheme) -> Unit,
    onToggleStartOnBoot: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalAutoCinePalette.current
    val context = LocalContext.current
    var showDiagnostics by remember { mutableStateOf(false) }
    val updateStatus by updateStatusFlow.collectAsState()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1420),
        titleContentColor = Color.White,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    VideonIcons.Settings,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Configurações",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                // 1. Tamanho da Interface (4 níveis fixos)
                Text(
                    text = "Tamanho da Interface",
                    color = Color(0xFFCBD5E1),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                val scaleRows = remember { UiScaleLevel.entries.chunked(2) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    scaleRows.forEach { rowLevels ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            rowLevels.forEach { level ->
                                val selected = level == currentScale
                                Surface(
                                    onClick = { onSelectScale(level) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) palette.accentDark else Color(0xFF1A2234),
                                    border = BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) palette.accent else Color(0x26FFFFFF)
                                    ),
                                    modifier = Modifier.weight(1f).height(48.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center,
                                        modifier = Modifier.padding(horizontal = 8.dp)
                                    ) {
                                        if (selected) {
                                            Icon(
                                                VideonIcons.Check,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = level.label,
                                            color = Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0x18FFFFFF))

                // 2. Tema de Cores (6 conjuntos pré-definidos)
                Text(
                    text = "Tema de Cores",
                    color = Color(0xFFCBD5E1),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                val themeRows = remember { AppColorTheme.entries.chunked(2) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    themeRows.forEach { rowThemes ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            rowThemes.forEach { theme ->
                                val selected = theme == currentTheme
                                Surface(
                                    onClick = { onSelectTheme(theme) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) theme.accentSoft else Color(0xFF1A2234),
                                    border = BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) theme.accent else Color(0x26FFFFFF)
                                    ),
                                    modifier = Modifier.weight(1f).height(48.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 10.dp)
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .background(theme.accent)
                                        ) {
                                            if (selected) {
                                                Icon(
                                                    VideonIcons.Check,
                                                    contentDescription = null,
                                                    tint = theme.onAccent,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = theme.label,
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0x18FFFFFF))

                // 3. Inicialização Automática ao Ligar a Multimídia (Boot / Pós-Chave ACC)
                Text(
                    text = "Inicialização Automática",
                    color = Color(0xFFCBD5E1),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Surface(
                    onClick = { onToggleStartOnBoot(!startOnBoot) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (startOnBoot) palette.accentSoft else Color(0xFF1A2234),
                    border = BorderStroke(
                        width = if (startOnBoot) 1.5.dp else 1.dp,
                        color = if (startOnBoot) palette.accent else Color(0x26FFFFFF)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (startOnBoot) palette.accent else Color(0xFF0F172A))
                        ) {
                            Icon(
                                imageVector = VideonIcons.PowerSettingsNew,
                                contentDescription = null,
                                tint = if (startOnBoot) palette.onAccent else Color(0xFF94A3B8),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Iniciar com a Multimídia",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (startOnBoot) {
                                    "Ativado: abre o app e retoma o último vídeo automaticamente ao ligar o carro."
                                } else {
                                    "Desativado: o aplicativo só abrirá quando você tocar no ícone."
                                },
                                color = Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Checkbox(
                            checked = startOnBoot,
                            onCheckedChange = { onToggleStartOnBoot(it) },
                            colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                        )
                    }
                }

                // Permissão "Sobrepor outros apps" (SYSTEM_ALERT_WINDOW) necessária no Android 10+ para abrir sozinho
                val canDrawOverlays = remember(showDiagnostics, startOnBoot) {
                    runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
                }
                Surface(
                    onClick = {
                        runCatching {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = if (canDrawOverlays) Color(0xFF064E3B) else Color(0xFF1A2234),
                    border = BorderStroke(1.dp, if (canDrawOverlays) Color(0xFF34D399) else palette.accent),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                        Text(
                            text = if (canDrawOverlays) {
                                "Permissão Abrir Sozinho (Sobrepor Apps): ATIVADA"
                            } else {
                                "Liberar Abertura Automática (Sobrepor Apps)"
                            },
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                HorizontalDivider(color = Color(0x18FFFFFF))

                // 4. Atualização Automática direto no App (VIDEON)
                Text(
                    text = "Atualização do VIDEON (v${BuildConfig.VERSION_NAME})",
                    color = Color(0xFFCBD5E1),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF151E2E),
                    border = BorderStroke(1.dp, Color(0x26FFFFFF)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        val statusLabel = when (val st = updateStatus) {
                            UpdateStatus.Idle -> "Recebe novas versões automaticamente pelo Wi-Fi."
                            UpdateStatus.Checking -> "Verificando se há nova versão..."
                            UpdateStatus.UpToDate -> "VIDEON já está na versão mais recente (v${BuildConfig.VERSION_NAME})."
                            is UpdateStatus.Available -> "Nova versão v${st.info.versionName} (${st.info.abi}) disponível!"
                            is UpdateStatus.Downloading -> "Baixando v${st.info.versionName}: ${(st.progress * 100f).roundToInt()}%"
                            is UpdateStatus.ReadyToInstall -> "v${st.info.versionName} baixada! Toque abaixo para instalar."
                            is UpdateStatus.Error -> st.message
                        }
                        Text(
                            text = statusLabel,
                            color = Color(0xFFE2E8F0),
                            fontSize = 12.sp
                        )
                        if (updateStatus is UpdateStatus.Downloading) {
                            val prog = (updateStatus as UpdateStatus.Downloading).progress
                            LinearProgressIndicator(
                                progress = { prog.coerceIn(0f, 1f) },
                                color = palette.accent,
                                trackColor = Color(0x33FFFFFF),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                            )
                        }
                        val actionLabel = when (updateStatus) {
                            is UpdateStatus.Available -> "Baixar e Atualizar"
                            is UpdateStatus.ReadyToInstall -> "Instalar Agora"
                            UpdateStatus.Checking -> "Verificando..."
                            is UpdateStatus.Downloading -> "Baixando..."
                            else -> "Verificar Atualizações"
                        }
                        val actionEnabled = updateStatus !is UpdateStatus.Checking && updateStatus !is UpdateStatus.Downloading
                        Button(
                            onClick = {
                                if (updateStatus is UpdateStatus.Available || updateStatus is UpdateStatus.ReadyToInstall) {
                                    onInstallUpdate()
                                } else {
                                    onCheckUpdate()
                                }
                            },
                            enabled = actionEnabled,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accentDark,
                                contentColor = Color.White
                            ),
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) {
                            Icon(
                                imageVector = VideonIcons.Download,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(actionLabel, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                HorizontalDivider(color = Color(0x18FFFFFF))

                // 5. Diagnóstico de Volume / Brilho Real da Multimídia + Permissão WRITE_SETTINGS
                Text(
                    text = "Hardware da Multimídia",
                    color = Color(0xFFCBD5E1),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )

                val canWriteBrightness = remember(showDiagnostics) {
                    runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        onClick = {
                            runCatching {
                                val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (canWriteBrightness) Color(0xFF064E3B) else Color(0xFF1A2234),
                        border = BorderStroke(1.dp, if (canWriteBrightness) Color(0xFF34D399) else Color(0x26FFFFFF)),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text(
                                text = if (canWriteBrightness) "Brilho Sistema: OK" else "Liberar Brilho",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Surface(
                        onClick = { showDiagnostics = true },
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF1A2234),
                        border = BorderStroke(1.dp, palette.accent),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text(
                                text = "Diagnóstico Áudio",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("Concluir", fontWeight = FontWeight.Bold)
            }
        }
    )

    if (showDiagnostics) {
        HeadUnitDiagnosticsDialog(
            onDismiss = { showDiagnostics = false }
        )
    }
}

private fun buildHeadUnitDiagnosticsText(context: Context): String {
    val sb = StringBuilder(512)
    sb.append("Dispositivo: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
    sb.append("Placa/HW: ").append(Build.BOARD).append(" / ").append(Build.HARDWARE).append('\n')
    sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
    sb.append("Build: ").append(Build.DISPLAY).append('\n')

    val canWrite = runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
    val sysBright = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrDefault(-1)
    sb.append("Brilho sys=").append(sysBright).append(" | WRITE_SETTINGS=").append(if (canWrite) "SIM" else "NAO").append('\n')

    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    if (am != null) {
        sb.append("\nStreams AudioManager (atual/max):\n")
        val names = mapOf(
            0 to "VOICE",
            1 to "SYS",
            2 to "RING",
            3 to "MUSIC",
            4 to "ALARM",
            5 to "NOTIF",
            6 to "BT_SCO",
            7 to "ENF_AUD",
            8 to "DTMF",
            9 to "TTS",
            10 to "ACCESS",
            11 to "EXTRA11"
        )
        for (stream in 0..11) {
            runCatching {
                val cur = am.getStreamVolume(stream)
                val max = am.getStreamMaxVolume(stream)
                if (max > 0) {
                    val label = names[stream] ?: "S$stream"
                    sb.append("  [$stream] ").append(label).append(": ").append(cur).append('/').append(max).append('\n')
                }
            }
        }
    }

    val keywords = listOf("syu", "tw.", "xyauto", "fyt", "topway", "ts.", "qf.", "mcu", "car", "atc", "canbus", "forfan", "nwd", "zlink")
    val carPackages: List<String> = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getInstalledPackages(0)
            .map { it.packageName }
            .filter { pkg -> keywords.any { kw -> pkg.contains(kw, ignoreCase = true) } }
            .sorted()
            .take(12)
    }.getOrDefault(emptyList<String>())

    if (carPackages.isNotEmpty()) {
        sb.append("\nPacotes Carro/MCU:\n")
        carPackages.forEach { pkg -> sb.append("  • ").append(pkg).append('\n') }
    }
    return sb.toString().trim()
}

@Composable
private fun HeadUnitDiagnosticsDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalAutoCinePalette.current
    var reportText by remember { mutableStateOf("Lendo central multimídia...") }
    var refreshNonce by remember { mutableStateOf(0) }

    LaunchedEffect(refreshNonce) {
        reportText = withContext(Dispatchers.IO) {
            buildHeadUnitDiagnosticsText(context)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1420),
        titleContentColor = Color.White,
        title = {
            Text(
                text = "Diagnóstico de Volume e Brilho",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                            runCatching {
                                am?.adjustSuggestedStreamVolume(
                                    AudioManager.ADJUST_LOWER,
                                    AudioManager.STREAM_MUSIC,
                                    AudioManager.FLAG_SHOW_UI
                                )
                            }
                            refreshNonce++
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B), contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Vol -", fontSize = 13.sp)
                    }
                    Button(
                        onClick = {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                            runCatching {
                                am?.adjustSuggestedStreamVolume(
                                    AudioManager.ADJUST_RAISE,
                                    AudioManager.STREAM_MUSIC,
                                    AudioManager.FLAG_SHOW_UI
                                )
                            }
                            refreshNonce++
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B), contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Vol +", fontSize = 13.sp)
                    }
                    Button(
                        onClick = { refreshNonce++ },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accentDark, contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Ler", fontSize = 13.sp)
                    }
                }

                Text(
                    text = reportText,
                    color = Color(0xFFE2E8F0),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.onAccent)
            ) {
                Text("Fechar", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Immutable
private data class FolderOriginGroup(
    val label: String,
    val folders: List<FolderEntry>
)

@Composable
private fun AllFoldersFilterDialog(
    folders: List<FolderEntry>,
    initialSelectedIds: Set<String>?,
    onDismiss: () -> Unit,
    onApply: (Set<String>?) -> Unit
) {
    val palette = LocalAutoCinePalette.current
    var draftSelected by remember(folders, initialSelectedIds) {
        mutableStateOf(
            initialSelectedIds ?: folders.map { it.id }.toSet()
        )
    }

    // Tudo inicia RECOLHIDO por padrão: apenas os grupos principais (Pen Drive, Cartão SD, Memória Interna)
    // aparecem fechados inicialmente, e cada nível expande sob demanda ao tocar na seta/grupo.
    var expandedGroups by remember(folders) { mutableStateOf(emptySet<String>()) }
    var expandedFolderIds by remember(folders) { mutableStateOf(emptySet<String>()) }

    val groups = remember(folders) {
        val priorityOrder = listOf("Pen Drive", "Cartão SD", "Memória Interna")
        val grouped = folders.groupBy { it.sourceLabel.ifBlank { "Memória Interna" } }
        val orderedKeys = priorityOrder.filter { it in grouped.keys } +
            grouped.keys.filter { it !in priorityOrder }.sorted()
        orderedKeys.map { label ->
            FolderOriginGroup(label = label, folders = grouped[label].orEmpty())
        }
    }

    // Mapeia rapidamente quais pastas possuem subpastas filhas dentro do mesmo grupo/prefixo
    val childrenInfoByGroup = remember(groups) {
        groups.associate { group ->
            val byPrefixAndPath = HashMap<Pair<String, List<String>>, FolderEntry>()
            val hasChildrenSet = HashSet<String>()
            val parentIdByFolderId = HashMap<String, String>()

            group.folders.forEach { entry ->
                val prefix = entry.id.substringBefore(':', "")
                byPrefixAndPath[prefix to entry.relativePath] = entry
            }
            group.folders.forEach { entry ->
                if (entry.relativePath.isNotEmpty()) {
                    val prefix = entry.id.substringBefore(':', "")
                    val parentPath = entry.relativePath.dropLast(1)
                    val parent = byPrefixAndPath[prefix to parentPath]
                    if (parent != null && parent.id != entry.id) {
                        hasChildrenSet.add(parent.id)
                        parentIdByFolderId[entry.id] = parent.id
                    }
                }
            }
            group.label to (hasChildrenSet to parentIdByFolderId)
        }
    }

    val allFolderIds = remember(folders) { folders.map { it.id }.toSet() }
    val hasExpandedNodes by remember {
        derivedStateOf { expandedGroups.isNotEmpty() || expandedFolderIds.isNotEmpty() }
    }

    val groupMetadata = remember(groups) {
        groups.associate { group ->
            group.label to (
                group.folders.map { it.id }.toSet() to
                    group.folders.sumOf { it.videoCount.coerceAtLeast(0) }
                )
        }
    }

    val visibleFoldersByGroup: Map<String, List<FolderEntry>> by remember(groups, childrenInfoByGroup) {
        derivedStateOf<Map<String, List<FolderEntry>>> {
            groups.associate { group ->
                val isGroupExpanded = group.label in expandedGroups
                if (!isGroupExpanded) {
                    group.label to emptyList<FolderEntry>()
                } else {
                    val parentIdMap = childrenInfoByGroup[group.label]?.second.orEmpty()
                    val visible: List<FolderEntry> = group.folders.filter { entry ->
                        var parentId = parentIdMap[entry.id]
                        var ancestorsExpanded = true
                        while (parentId != null) {
                            if (parentId !in expandedFolderIds) {
                                ancestorsExpanded = false
                                break
                            }
                            parentId = parentIdMap[parentId]
                        }
                        ancestorsExpanded
                    }
                    group.label to visible
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = Color(0xFF0E1420),
            border = BorderStroke(1.dp, Color(0x2BFFFFFF)),
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .fillMaxHeight(0.88f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 22.dp, vertical = 18.dp)
            ) {
                // Cabeçalho amplo com título e atalhos rápidos na mesma linha
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Selecionar Pastas para \"Todas\"",
                        color = Color.White,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { draftSelected = allFolderIds }) {
                            Text("Marcar todas", color = palette.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        TextButton(onClick = { draftSelected = emptySet() }) {
                            Text("Limpar", color = Color(0xFFCBD5E1), fontSize = 14.sp)
                        }
                        if (hasExpandedNodes) {
                            TextButton(
                                onClick = {
                                    expandedGroups = emptySet()
                                    expandedFolderIds = emptySet()
                                }
                            ) {
                                Text("Recolher", color = Color(0xFFCBD5E1), fontSize = 14.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = Color(0x18FFFFFF))
                Spacer(Modifier.height(10.dp))

                // Lista ampla ocupando toda a área central do modal para navegar/expandir pastas com folga
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    groups.forEach { group ->
                        val isGroupExpanded = group.label in expandedGroups
                        val (groupIds, totalVideosInGroup) = groupMetadata[group.label] ?: (emptySet<String>() to 0)
                        val selectedCount = group.folders.count { it.id in draftSelected }
                        val allInGroupSelected = groupIds.isNotEmpty() && selectedCount == groupIds.size
                        val groupIcon = when (group.label) {
                            "Pen Drive" -> VideonIcons.Usb
                            "Cartão SD" -> VideonIcons.SdCard
                            else -> VideonIcons.Storage
                        }

                        item(key = "group_${group.label}", contentType = "group_header") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 5.dp)
                                    .clip(RowShape14)
                                    .background(Color(0xFF151E2E))
                                    .border(1.dp, SubtleBorderColor, RowShape14)
                                    .clickable {
                                        expandedGroups = if (isGroupExpanded) {
                                            expandedGroups - group.label
                                        } else {
                                            expandedGroups + group.label
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 12.dp)
                            ) {
                                Icon(
                                    imageVector = if (isGroupExpanded) {
                                        VideonIcons.KeyboardArrowDown
                                    } else {
                                        VideonIcons.ChevronRight
                                    },
                                    contentDescription = if (isGroupExpanded) "Recolher ${group.label}" else "Expandir ${group.label}",
                                    tint = palette.accent,
                                    modifier = Modifier.size(30.dp)
                                )
                                Checkbox(
                                    checked = allInGroupSelected,
                                    onCheckedChange = { checked ->
                                        draftSelected = if (checked) {
                                            draftSelected + groupIds
                                        } else {
                                            draftSelected - groupIds
                                        }
                                    },
                                    colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                )
                                Icon(
                                    imageVector = groupIcon,
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = group.label,
                                        color = Color.White,
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "$selectedCount/${group.folders.size} pastas · $totalVideosInGroup vídeos",
                                        color = Color(0xFF94A3B8),
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }

                        if (isGroupExpanded) {
                            val hasChildrenSet = childrenInfoByGroup[group.label]?.first.orEmpty()
                            val visibleInGroup: List<FolderEntry> = visibleFoldersByGroup[group.label].orEmpty()

                            items(
                                items = visibleInGroup,
                                key = { folder -> "folder_${group.label}_${folder.id}" },
                                contentType = { "folder_item" }
                            ) { folder ->
                                val checked = folder.id in draftSelected
                                val hasSubfolders = folder.id in hasChildrenSet
                                val isFolderExpanded = folder.id in expandedFolderIds
                                val indentDp = (18 + folder.depth * 24).coerceAtMost(140)

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp)
                                        .clip(IconBoxShape12)
                                        .background(if (checked) Color(0x1438BDF8) else Color.Transparent)
                                        .clickable {
                                            draftSelected = if (checked) {
                                                draftSelected - folder.id
                                            } else {
                                                draftSelected + folder.id
                                            }
                                        }
                                        .padding(start = indentDp.dp, top = 8.dp, bottom = 8.dp, end = 10.dp)
                                ) {
                                    if (hasSubfolders) {
                                        IconButton(
                                            onClick = {
                                                expandedFolderIds = if (isFolderExpanded) {
                                                    expandedFolderIds - folder.id
                                                } else {
                                                    expandedFolderIds + folder.id
                                                }
                                            },
                                            modifier = Modifier.size(44.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isFolderExpanded) {
                                                    VideonIcons.KeyboardArrowDown
                                                } else {
                                                    VideonIcons.ChevronRight
                                                },
                                                contentDescription = if (isFolderExpanded) "Recolher ${folder.name}" else "Expandir ${folder.name}",
                                                tint = palette.accent,
                                                modifier = Modifier.size(26.dp)
                                            )
                                        }
                                    } else {
                                        Spacer(Modifier.width(44.dp))
                                    }

                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { isChecked ->
                                            draftSelected = if (isChecked) {
                                                draftSelected + folder.id
                                            } else {
                                                draftSelected - folder.id
                                            }
                                        },
                                        colors = CheckboxDefaults.colors(checkedColor = palette.accent)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = folder.name,
                                            color = Color.White,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val countText = if (folder.videoCount >= 0) {
                                            "${folder.videoCount} vídeos"
                                        } else {
                                            "Pasta"
                                        }
                                        Text(
                                            text = if (hasSubfolders) "$countText · toque na seta para expandir subpastas" else countText,
                                            color = Color(0xFF94A3B8),
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = Color(0x18FFFFFF))
                Spacer(Modifier.height(12.dp))

                // Rodapé com contagem selecionada + botões amplos Cancelar / Aplicar
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "${draftSelected.size} de ${allFolderIds.size} pastas selecionadas",
                        color = Color(0xFF94A3B8),
                        fontSize = 14.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Cancelar", color = Color(0xFFCBD5E1), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                        Button(
                            onClick = {
                                val normalized = if (draftSelected == allFolderIds) null else draftSelected
                                onApply(normalized)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accentDark,
                                contentColor = Color.White
                            ),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Aplicar", fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 12.dp))
                        }
                    }
                }
            }
        }
    }
}
