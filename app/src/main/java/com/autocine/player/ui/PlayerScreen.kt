package com.autocine.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.autocine.player.data.StorageSlot
import com.autocine.player.viewmodel.PlayerViewModel
import com.autocine.player.vlc.VlcPlayerEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.videolan.libvlc.util.VLCVideoLayout

@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel,
    engine: VlcPlayerEngine?,
    screenDimAlpha: Float = 0f,
    onEnterPip: () -> Unit,
    onPickFolderForSlot: (StorageSlot) -> Unit,
    onAdjustBrightness: (Float) -> Unit,
    onGetBrightness: () -> Float,
    onStepVolume: (Int) -> Float,
    onGetVolume: () -> Float
) {
    // Separa o estado estrutural (sem positionMs) para que o Split-Screen e a LazyColumn
    // NÃO recomponham a cada tick de progresso do vídeo em hardware modesto.
    val layoutModeFlow = remember {
        viewModel.uiState
            .map { Triple(it.isSplitScreen, it.isInPipMode, it.isPlaying) }
            .distinctUntilChanged()
    }
    val layoutMode by layoutModeFlow.collectAsState(
        initial = Triple(false, false, false)
    )
    val (isSplitScreen, isInPipMode, isPlaying) = layoutMode

    var controlsVisible by remember { mutableStateOf(true) }

    // Oculta automaticamente os controles após 4.5 segundos em tela cheia
    LaunchedEffect(controlsVisible, isPlaying, isSplitScreen, isInPipMode) {
        if (controlsVisible && isPlaying && !isSplitScreen && !isInPipMode) {
            delay(4500L)
            controlsVisible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (isSplitScreen && !isInPipMode) {
            SplitScreenContent(
                viewModel = viewModel,
                engine = engine,
                onExpandToFullscreen = {
                    controlsVisible = true
                    viewModel.setSplitScreen(false)
                },
                onEnterPip = onEnterPip,
                onPickFolderForSlot = onPickFolderForSlot
            )
        } else {
            FullscreenContent(
                viewModel = viewModel,
                engine = engine,
                screenDimAlpha = screenDimAlpha,
                isInPipMode = isInPipMode,
                controlsVisible = controlsVisible,
                onToggleControls = { controlsVisible = !controlsVisible },
                onEnterPip = onEnterPip,
                onAdjustBrightness = onAdjustBrightness,
                onGetBrightness = onGetBrightness,
                onStepVolume = onStepVolume,
                onGetVolume = onGetVolume
            )
        }
    }
}

@Composable
private fun SplitScreenContent(
    viewModel: PlayerViewModel,
    engine: VlcPlayerEngine?,
    onExpandToFullscreen: () -> Unit,
    onEnterPip: () -> Unit,
    onPickFolderForSlot: (StorageSlot) -> Unit
) {
    // PlayerUiState já é isolado de positionMs/durationMs: zero recomposições por tick de tempo
    val state by viewModel.uiState.collectAsState()
    val onSelectSlot = remember(viewModel, onPickFolderForSlot) {
        { slot: StorageSlot -> viewModel.selectStorageSlot(slot, onPickFolderForSlot) }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // Esquerda: Mini-Player com VlcVideoSurface nativo + Controles + Armazenamento
        SplitScreenLeftPane(
            isPlaying = state.isPlaying,
            activeStorageSlot = state.activeStorageSlot,
            hasCustomAllFilter = state.selectedAllFolderIds != null,
            videoSurface = {
                VlcVideoSurface(
                    engine = engine,
                    modifier = Modifier.fillMaxSize()
                )
            },
            onExpandVideo = onExpandToFullscreen,
            onTogglePlayPause = viewModel::togglePlayPause,
            onPrev = viewModel::playPrevious,
            onNext = viewModel::playNext,
            onEnterPip = onEnterPip,
            onSelectStorageSlot = onSelectSlot,
            onOpenAllFilter = viewModel::openAllFoldersFilter,
            modifier = Modifier
                .weight(0.40f)
                .fillMaxHeight()
                .padding(14.dp)
        )

        // Direita: Navegação instantânea por subpastas + Lista com miniaturas sob demanda, busca com Limpar, configurações, auto-update, refresh e delete
        SplitScreenFileList(
            state = state,
            updateStatusFlow = viewModel.updateStatus,
            onCheckUpdate = { viewModel.checkForAppUpdate(manual = true) },
            onInstallUpdate = viewModel::downloadAndInstallUpdate,
            onDismissUpdate = viewModel::dismissUpdateNotice,
            onSelectVideo = viewModel::playVideoFromList,
            onOpenSubfolder = viewModel::openSubfolder,
            onNavigateUp = viewModel::navigateUpFolder,
            onNavigateBreadcrumb = viewModel::navigateToBreadcrumb,
            onOpenAllFilter = viewModel::openAllFoldersFilter,
            onDismissAllFilter = viewModel::closeAllFoldersFilter,
            onApplyAllFilter = viewModel::applyAllFoldersSelection,
            onOpenSettings = viewModel::openSettings,
            onDismissSettings = viewModel::closeSettings,
            onSelectUiScale = viewModel::setUiScaleLevel,
            onSelectColorTheme = viewModel::setColorTheme,
            onToggleStartOnBoot = viewModel::setStartOnBoot,
            onSearchChange = viewModel::updateSearchQuery,
            onRefresh = viewModel::refreshCurrentFolder,
            onCycleSort = viewModel::cycleSortOrder,
            onRequestDelete = viewModel::requestDelete,
            onConfirmDelete = viewModel::confirmDelete,
            onCancelDelete = viewModel::cancelDelete,
            modifier = Modifier
                .weight(0.60f)
                .fillMaxHeight()
        )
    }
}

@Composable
private fun FullscreenContent(
    viewModel: PlayerViewModel,
    engine: VlcPlayerEngine?,
    screenDimAlpha: Float,
    isInPipMode: Boolean,
    controlsVisible: Boolean,
    onToggleControls: () -> Unit,
    onEnterPip: () -> Unit,
    onAdjustBrightness: (Float) -> Unit,
    onGetBrightness: () -> Float,
    onStepVolume: (Int) -> Float,
    onGetVolume: () -> Float
) {
    // PlayerUiState não muda a cada segundo: apenas FullScreenProgressBar observa playbackProgress
    val state by viewModel.uiState.collectAsState()
    val getPositionMs = remember(viewModel) { { viewModel.playbackProgress.value.positionMs } }
    val getDurationMs = remember(viewModel) { { viewModel.playbackProgress.value.durationMs } }
    val onOpenSplitList = remember(viewModel) { { viewModel.setSplitScreen(true) } }

    Box(modifier = Modifier.fillMaxSize()) {
        // Superfície de vídeo nativa da libVLC diretamente na raiz (arquitetura preservada)
        VlcVideoSurface(
            engine = engine,
            modifier = Modifier.fillMaxSize()
        )

        // Camada de atenuação noturna translúcida (somente quando o usuário reduz brilho abaixo de 100%,
        // garantindo controle visual imediato mesmo quando o MCU trava o backlight LCD físico).
        if (screenDimAlpha > 0.005f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = screenDimAlpha.coerceIn(0f, 0.78f)))
            )
        }

        if (!isInPipMode) {
            GestureOverlay(
                getPositionMs = getPositionMs,
                getDurationMs = getDurationMs,
                onTapToggleControls = onToggleControls,
                onSeekCommit = viewModel::seekTo,
                onGetBrightness = onGetBrightness,
                onAdjustBrightness = onAdjustBrightness,
                onGetVolume = onGetVolume,
                onStepVolume = onStepVolume
            )

            FullScreenControls(
                visible = controlsVisible,
                state = state,
                progressFlow = viewModel.playbackProgress,
                onTogglePlayPause = viewModel::togglePlayPause,
                onPrev = viewModel::playPrevious,
                onNext = viewModel::playNext,
                onSeek = viewModel::seekTo,
                onCycleMode = viewModel::cyclePlaybackMode,
                onCycleAspect = viewModel::cycleAspectRatio,
                onOpenSplitList = onOpenSplitList,
                onEnterPip = onEnterPip
            )
        }
    }
}

@Composable
private fun VlcVideoSurface(
    engine: VlcPlayerEngine?,
    modifier: Modifier = Modifier
) {
    val currentEngine by rememberUpdatedState(engine)
    var videoLayoutRef by remember { mutableStateOf<VLCVideoLayout?>(null) }

    // Garante anexação imediata assim que o engine conectar ou a View ficar pronta
    LaunchedEffect(engine, videoLayoutRef) {
        val layout = videoLayoutRef
        if (engine != null && layout != null) {
            engine.attachVideoLayout(layout)
        }
    }

    // Desanexa com segurança quando esta instância específica da superfície sair de tela
    DisposableEffect(Unit) {
        onDispose {
            val layout = videoLayoutRef
            if (layout != null) {
                currentEngine?.detachVideoLayout(layout)
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            VLCVideoLayout(context).also { layout ->
                videoLayoutRef = layout
                engine?.attachVideoLayout(layout)
            }
        },
        update = { layout ->
            engine?.attachVideoLayout(layout)
        }
    )
}
