package com.foss.ytportrait

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.foss.ytportrait.data.NewPipeRepository
import com.foss.ytportrait.data.PlayableStream
import com.foss.ytportrait.device.DeviceCapabilityProfiler
import com.foss.ytportrait.device.DeviceProfile
import com.foss.ytportrait.device.ThermalState
import com.foss.ytportrait.player.VirtualCameraGLSurfaceView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.stream.StreamInfoItem

enum class FramingMode(val label: String) {
    SMART_PORTRAIT("Smart 9:16"),
    AMBIENT_FIT("16:9 Ambient Fit"),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as YtPortraitApp

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(deviceProfile = app.deviceProfile)
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun MainScreen(deviceProfile: DeviceProfile) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { NewPipeRepository() }
    val profiler = remember { DeviceCapabilityProfiler(context) }

    var showLowEndWarning by remember { mutableStateOf(deviceProfile.shouldWarnBeforeMl) }
    var framingMode by remember { mutableStateOf(FramingMode.SMART_PORTRAIT) }
    var effectiveMlFps by remember { mutableIntStateOf(deviceProfile.tier.targetMlFps) }
    var thermalState by remember { mutableStateOf(ThermalState.NORMAL) }
    var thermalBannerDismissed by remember { mutableStateOf(false) }

    var manualOverride by remember { mutableStateOf(false) }
    var manualCenterX by remember { mutableFloatStateOf(0.5f) }
    var manualZoom by remember { mutableFloatStateOf(1.0f) }

    var searchQuery by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var searchResults by remember { mutableStateOf<List<StreamInfoItem>>(emptyList()) }
    var activeStream by remember { mutableStateOf<PlayableStream?>(null) }

    var glSurfaceViewRef by remember { mutableStateOf<VirtualCameraGLSurfaceView?>(null) }
    val exoPlayer = remember { ExoPlayer.Builder(context).build() }

    // Periodic thermal guardrail check during playback
    LaunchedEffect(activeStream, framingMode) {
        while (activeStream != null) {
            val state = profiler.currentThermalState()
            thermalState = state
            when (state) {
                ThermalState.MODERATE_WARNING -> {
                    effectiveMlFps = minOf(effectiveMlFps, 1)
                    glSurfaceViewRef?.setTargetMlFps(effectiveMlFps)
                }
                ThermalState.SEVERE_THROTTLE -> {
                    framingMode = FramingMode.AMBIENT_FIT
                    glSurfaceViewRef?.setFramingMode(FramingMode.AMBIENT_FIT)
                }
                ThermalState.NORMAL -> {
                    effectiveMlFps = deviceProfile.tier.targetMlFps
                    glSurfaceViewRef?.setTargetMlFps(effectiveMlFps)
                }
            }
            delay(5_000L)
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                glSurfaceViewRef?.setVideoSize(videoSize.width, videoSize.height)
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            glSurfaceViewRef?.release()
        }
    }

    if (showLowEndWarning) {
        AlertDialog(
            onDismissRequest = { showLowEndWarning = false },
            title = { Text("Low-RAM Device Detected") },
            text = {
                Text(
                    "Your device has ${deviceProfile.totalRamMb} MB RAM (< 4 GB). " +
                        "Smart 9:16 reframing will run at 1 FPS to keep the app responsive, " +
                        "which may cause slower camera tracking, extra battery drain, or device warmth on long videos."
                )
            },
            confirmButton = {
                Button(onClick = {
                    framingMode = FramingMode.SMART_PORTRAIT
                    showLowEndWarning = false
                }) {
                    Text("Continue at 1 FPS")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    framingMode = FramingMode.AMBIENT_FIT
                    showLowEndWarning = false
                }) {
                    Text("Use 16:9 Ambient Fit")
                }
            },
        )
    }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "YT Portrait (FOSS)",
                style = MaterialTheme.typography.headlineSmall,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AssistChip(
                    onClick = {},
                    label = {
                        Text("${deviceProfile.tier.label} • $effectiveMlFps FPS")
                    },
                )
                OutlinedButton(
                    onClick = {
                        val next = if (framingMode == FramingMode.SMART_PORTRAIT) {
                            FramingMode.AMBIENT_FIT
                        } else {
                            FramingMode.SMART_PORTRAIT
                        }
                        framingMode = next
                        glSurfaceViewRef?.setFramingMode(next)
                    }
                ) {
                    Text(framingMode.label)
                }
                if (manualOverride) {
                    TextButton(
                        onClick = {
                            manualOverride = false
                            manualCenterX = 0.5f
                            manualZoom = 1.0f
                            glSurfaceViewRef?.resetAutoCamera()
                        }
                    ) {
                        Text("Reset Auto")
                    }
                }
            }

            if (thermalState == ThermalState.MODERATE_WARNING &&
                !thermalBannerDismissed &&
                framingMode == FramingMode.SMART_PORTRAIT
            ) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Device warming up — stepped down to $effectiveMlFps FPS.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            framingMode = FramingMode.AMBIENT_FIT
                            glSurfaceViewRef?.setFramingMode(FramingMode.AMBIENT_FIT)
                            thermalBannerDismissed = true
                        }) {
                            Text("16:9 Fit")
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Search YouTube or paste URL") },
                    singleLine = true,
                )
                Button(
                    onClick = {
                        val q = searchQuery.trim()
                        if (q.isEmpty()) return@Button
                        isLoading = true
                        errorMessage = null
                        scope.launch {
                            if (q.startsWith("http://") || q.startsWith("https://")) {
                                repository.getPlayableStream(q)
                                    .onSuccess { stream ->
                                        activeStream = stream
                                        glSurfaceViewRef?.resetAutoCamera()
                                        playStream(exoPlayer, stream)
                                    }
                                    .onFailure { errorMessage = it.message ?: "Failed to load video" }
                            } else {
                                repository.searchVideos(q)
                                    .onSuccess { searchResults = it }
                                    .onFailure { errorMessage = it.message ?: "Search failed" }
                            }
                            isLoading = false
                        }
                    }
                ) {
                    Text("Go")
                }
            }

            if (isLoading) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }

            errorMessage?.let { msg ->
                Text(text = msg, color = MaterialTheme.colorScheme.error)
            }

            activeStream?.let { stream ->
                Text(
                    text = "${stream.title} (${stream.resolution})",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .aspectRatio(9f / 16f, matchHeightConstraintsFirst = true)
                        .pointerInput(framingMode) {
                            detectTapGestures(
                                onDoubleTap = {
                                    manualOverride = false
                                    manualCenterX = 0.5f
                                    manualZoom = 1.0f
                                    glSurfaceViewRef?.resetAutoCamera()
                                },
                                onTap = {
                                    if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                },
                            )
                        }
                        .pointerInput(framingMode) {
                            if (framingMode == FramingMode.SMART_PORTRAIT) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    manualOverride = true
                                    manualCenterX = (manualCenterX - pan.x / 1000f).coerceIn(0f, 1f)
                                    manualZoom = (manualZoom * zoom).coerceIn(1f, 3f)
                                    glSurfaceViewRef?.setManualOverride(
                                        enabled = true,
                                        centerX = manualCenterX,
                                        zoom = manualZoom,
                                    )
                                }
                            }
                        },
                ) {
                    AndroidView(
                        factory = { ctx ->
                            VirtualCameraGLSurfaceView(
                                context = ctx,
                                onSurfaceReady = { surface ->
                                    exoPlayer.setVideoSurface(surface)
                                },
                            ).apply {
                                setFramingMode(framingMode)
                                setTargetMlFps(effectiveMlFps)
                                glSurfaceViewRef = this
                            }
                        },
                        update = { view ->
                            view.setFramingMode(framingMode)
                            view.setTargetMlFps(effectiveMlFps)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            if (activeStream == null || searchResults.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(searchResults) { item ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    isLoading = true
                                    errorMessage = null
                                    scope.launch {
                                        repository.getPlayableStream(item.url)
                                            .onSuccess { stream ->
                                                activeStream = stream
                                                glSurfaceViewRef?.resetAutoCamera()
                                                playStream(exoPlayer, stream)
                                            }
                                            .onFailure { errorMessage = it.message ?: "Failed to load video" }
                                        isLoading = false
                                    }
                                }
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(text = item.name, style = MaterialTheme.typography.titleSmall)
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = item.uploaderName ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun playStream(exoPlayer: ExoPlayer, stream: PlayableStream) {
    val dataSourceFactory = DefaultHttpDataSource.Factory()
    if (stream.isMuxed || stream.audioUrl == null) {
        exoPlayer.setMediaItem(MediaItem.fromUri(stream.videoUrl))
    } else {
        val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(stream.videoUrl))
        val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(stream.audioUrl))
        exoPlayer.setMediaSource(MergingMediaSource(videoSource, audioSource))
    }
    exoPlayer.prepare()
    exoPlayer.playWhenReady = true
}
