package com.foss.ytportrait

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.foss.ytportrait.data.NewPipeRepository
import com.foss.ytportrait.data.PlayableStream
import com.foss.ytportrait.device.DeviceCapabilityProfiler
import com.foss.ytportrait.device.DeviceProfile
import com.foss.ytportrait.device.ThermalState
import com.foss.ytportrait.player.VirtualCameraGLSurfaceView
import com.foss.ytportrait.reframe.DetectedFaceBox
import kotlinx.coroutines.delay
import java.util.Locale

class PlayerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val videoUrl = intent.getStringExtra(EXTRA_VIDEO_URL)
        if (videoUrl.isNullOrBlank()) {
            finish()
            return
        }
        val initialTitle = intent.getStringExtra(EXTRA_VIDEO_TITLE) ?: "Loading..."
        val initialUploader = intent.getStringExtra(EXTRA_UPLOADER) ?: ""
        val initialFramingMode = intent.getStringExtra(EXTRA_FRAMING_MODE)
            ?.let { runCatching { FramingMode.valueOf(it) }.getOrNull() }
            ?: FramingMode.SMART_PORTRAIT

        val app = application as YtPortraitApp

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    PlayerScreen(
                        videoPageUrl = videoUrl,
                        initialTitle = initialTitle,
                        initialUploader = initialUploader,
                        initialFramingMode = initialFramingMode,
                        deviceProfile = app.deviceProfile,
                        onBack = { finish() },
                    )
                }
            }
        }
    }

    companion object {
        private const val EXTRA_VIDEO_URL = "extra_video_url"
        private const val EXTRA_VIDEO_TITLE = "extra_video_title"
        private const val EXTRA_UPLOADER = "extra_uploader"
        private const val EXTRA_FRAMING_MODE = "extra_framing_mode"

        fun createIntent(
            context: Context,
            videoUrl: String,
            title: String? = null,
            uploader: String? = null,
            framingMode: FramingMode = FramingMode.SMART_PORTRAIT,
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_VIDEO_URL, videoUrl)
                putExtra(EXTRA_VIDEO_TITLE, title)
                putExtra(EXTRA_UPLOADER, uploader)
                putExtra(EXTRA_FRAMING_MODE, framingMode.name)
            }
        }
    }
}

private const val FACE_DEBUG_SPEED = 0.25f

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlayerScreen(
    videoPageUrl: String,
    initialTitle: String,
    initialUploader: String,
    initialFramingMode: FramingMode,
    deviceProfile: DeviceProfile,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val repository = remember { NewPipeRepository() }
    val profiler = remember { DeviceCapabilityProfiler(context) }

    var framingMode by remember { mutableStateOf(initialFramingMode) }
    var effectiveMlFps by remember { mutableIntStateOf(deviceProfile.tier.targetMlFps) }
    var thermalState by remember { mutableStateOf(profiler.currentThermalState()) }
    var temperatureCelsius by remember { mutableStateOf(profiler.currentTemperatureCelsius()) }

    var manualOverride by remember { mutableStateOf(false) }
    var manualCenterX by remember { mutableFloatStateOf(0.5f) }
    var manualZoom by remember { mutableFloatStateOf(1.0f) }
    var lockThresholdPercent by remember { mutableIntStateOf(10) }
    var activeAnchorIndex by remember { mutableIntStateOf(2) }

    var activeStream by remember { mutableStateOf<PlayableStream?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var userWantsPlay by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var screenFaces by remember { mutableStateOf<List<DetectedFaceBox>>(emptyList()) }

    var currentPositionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }

    var showControls by remember { mutableStateOf(true) }
    var interactionNonce by remember { mutableIntStateOf(0) }

    val mainPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            volume = 0f
            setPlaybackSpeed(FACE_DEBUG_SPEED)
        }
    }
    var glSurfaceViewRef by remember { mutableStateOf<VirtualCameraGLSurfaceView?>(null) }

    // Hide system bars for whole-screen playback
    LaunchedEffect(Unit) {
        val window = (context as? ComponentActivity)?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // Auto-hide playback controls while playing
    LaunchedEffect(showControls, interactionNonce, userWantsPlay) {
        if (showControls && userWantsPlay) {
            delay(3_500L)
            showControls = false
        }
    }

    // Resolve stream from NewPipeExtractor (video-only at 0.25x for face detection tuning)
    LaunchedEffect(videoPageUrl) {
        loadError = null
        repository.getPlayableStream(videoPageUrl)
            .onSuccess { stream ->
                activeStream = stream
                prepareVideoOnlyPlayer(
                    mainPlayer = mainPlayer,
                    stream = stream,
                )
            }
            .onFailure {
                loadError = it.message ?: "Failed to load video stream"
                isBuffering = false
            }
    }

    // Track playback position & keep 0.25x speed applied
    LaunchedEffect(activeStream, userWantsPlay) {
        while (activeStream != null) {
            val mainPos = mainPlayer.currentPosition.coerceAtLeast(0L)
            glSurfaceViewRef?.setPlaybackPositionMs(mainPos)
            if (!isScrubbing) {
                currentPositionMs = mainPos
            }
            val dur = mainPlayer.duration
            if (dur > 0L) durationMs = dur
            if (mainPlayer.playWhenReady != userWantsPlay) {
                mainPlayer.playWhenReady = userWantsPlay
            }
            delay(80L)
        }
    }

    // Periodic temperature & thermal guardrail check
    LaunchedEffect(activeStream, framingMode) {
        while (true) {
            val state = profiler.currentThermalState()
            thermalState = state
            temperatureCelsius = profiler.currentTemperatureCelsius()
            when (state) {
                ThermalState.MODERATE_WARNING -> {
                    effectiveMlFps = minOf(effectiveMlFps, 5)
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
            delay(2_000L)
        }
    }

    // Pause on background / release on dispose
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                userWantsPlay = false
                mainPlayer.playWhenReady = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(mainPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                glSurfaceViewRef?.setVideoSize(videoSize.width, videoSize.height)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_IDLE
            }
        }
        mainPlayer.addListener(listener)
        onDispose {
            val window = (context as? ComponentActivity)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
            mainPlayer.removeListener(listener)
            mainPlayer.release()
            glSurfaceViewRef?.release()
        }
    }

    fun seekToPosition(targetMs: Long) {
        val clamped = if (durationMs > 0L) targetMs.coerceIn(0L, durationMs) else targetMs.coerceAtLeast(0L)
        currentPositionMs = clamped
        mainPlayer.seekTo(clamped)
        interactionNonce++
    }

    val thermalColor = when (thermalState) {
        ThermalState.NORMAL -> Color(0xFF81C784)
        ThermalState.MODERATE_WARNING -> Color(0xFFFFB74D)
        ThermalState.SEVERE_THROTTLE -> Color(0xFFE57373)
    }
    val thermalLabel = when (thermalState) {
        ThermalState.NORMAL -> "Normal"
        ThermalState.MODERATE_WARNING -> "Warm"
        ThermalState.SEVERE_THROTTLE -> "Hot"
    }
    val speakingCount = screenFaces.count { it.isSpeaking }
    val tempText = temperatureCelsius?.let {
        String.format(
            Locale.US,
            "%.1f°C • %d FPS • 0.25x • F:%d L:%d",
            it,
            effectiveMlFps,
            screenFaces.size,
            speakingCount,
        )
    } ?: "$thermalLabel • $effectiveMlFps FPS • 0.25x • F:${screenFaces.size} L:$speakingCount"

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .border(1.dp, Color.White.copy(alpha = 0.22f))
            .pointerInput(framingMode) {
                detectTapGestures(
                    onDoubleTap = {
                        manualOverride = false
                        manualCenterX = 0.5f
                        manualZoom = 1.0f
                        glSurfaceViewRef?.resetAutoCamera()
                    },
                    onTap = {
                        showControls = !showControls
                        interactionNonce++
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
                        mainPlayer.setVideoSurface(surface)
                    },
                    onAnchorChanged = { idx, _ ->
                        activeAnchorIndex = idx
                    },
                    onFacesUpdated = { faces ->
                        screenFaces = faces
                    },
                ).apply {
                    setFramingMode(framingMode)
                    setTargetMlFps(effectiveMlFps)
                    setAnchorThreshold(lockThresholdPercent / 100f)
                    glSurfaceViewRef = this
                }
            },
            update = { glView ->
                glView.setFramingMode(framingMode)
                glView.setTargetMlFps(effectiveMlFps)
                glView.setAnchorThreshold(lockThresholdPercent / 100f)
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Yellow face box + smaller Pink lip-movement box overlay
        Canvas(modifier = Modifier.fillMaxSize()) {
            val boxStroke = 3.dp.toPx()
            val dotRadius = 4.dp.toPx()
            val activePinkStroke = 3.dp.toPx()
            val idlePinkStroke = 1.6.dp.toPx()
            val pinkDotRadius = 3.dp.toPx()

            screenFaces.forEach { face ->
                val leftPx = face.left.coerceIn(0f, 1f) * size.width
                val topPx = face.top.coerceIn(0f, 1f) * size.height
                val rightPx = face.right.coerceIn(0f, 1f) * size.width
                val bottomPx = face.bottom.coerceIn(0f, 1f) * size.height
                val boxW = (rightPx - leftPx).coerceAtLeast(1f)
                val boxH = (bottomPx - topPx).coerceAtLeast(1f)

                drawRect(
                    color = Color.Yellow,
                    topLeft = Offset(leftPx, topPx),
                    size = Size(boxW, boxH),
                    style = Stroke(width = boxStroke),
                )
                drawCircle(
                    color = Color.Yellow,
                    radius = dotRadius,
                    center = Offset(leftPx + boxW * 0.5f, topPx + boxH * 0.5f),
                )

                face.mouthBox?.let { mouth ->
                    val mLeft = mouth.left.coerceIn(0f, 1f) * size.width
                    val mTop = mouth.top.coerceIn(0f, 1f) * size.height
                    val mRight = mouth.right.coerceIn(0f, 1f) * size.width
                    val mBottom = mouth.bottom.coerceIn(0f, 1f) * size.height
                    val mW = (mRight - mLeft).coerceAtLeast(1f)
                    val mH = (mBottom - mTop).coerceAtLeast(1f)

                    val pinkColor = if (face.isSpeaking) {
                        Color(0xFFFF2D87)
                    } else {
                        Color(0xFFFF80AB).copy(alpha = 0.65f)
                    }
                    drawRect(
                        color = pinkColor,
                        topLeft = Offset(mLeft, mTop),
                        size = Size(mW, mH),
                        style = Stroke(width = if (face.isSpeaking) activePinkStroke else idlePinkStroke),
                    )
                    if (face.isSpeaking) {
                        drawCircle(
                            color = pinkColor,
                            radius = pinkDotRadius,
                            center = Offset(mLeft + mW * 0.5f, mTop + mH * 0.5f),
                        )
                    }
                }
            }
        }

        // Always-visible Temperature + FPS + Look-Ahead Sync Overlay (Top-Left)
        Surface(
            color = Color.Black.copy(alpha = 0.62f),
            shape = RoundedCornerShape(50),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Thermostat,
                    contentDescription = "Device temperature",
                    tint = thermalColor,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = tempText,
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        // Top-Right Framing Mode + Lock Threshold + Reset Overlay
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.62f),
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    if (manualOverride) {
                        Text(
                            text = "Reset",
                            color = Color(0xFFFFB74D),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clickable {
                                    manualOverride = false
                                    manualCenterX = 0.5f
                                    manualZoom = 1.0f
                                    glSurfaceViewRef?.resetAutoCamera()
                                }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                        )
                    }
                    if (framingMode == FramingMode.SMART_PORTRAIT) {
                        Text(
                            text = if (lockThresholdPercent > 0) "Lock ${lockThresholdPercent}%" else "Free",
                            color = Color(0xFF90CAF9),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clickable {
                                    lockThresholdPercent = when (lockThresholdPercent) {
                                        10 -> 15
                                        15 -> 20
                                        20 -> 5
                                        5 -> 0
                                        else -> 10
                                    }
                                    glSurfaceViewRef?.setAnchorThreshold(lockThresholdPercent / 100f)
                                }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                        )
                    }
                    Text(
                        text = framingMode.label,
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .clickable {
                                val next = if (framingMode == FramingMode.SMART_PORTRAIT) {
                                    FramingMode.AMBIENT_FIT
                                } else {
                                    FramingMode.SMART_PORTRAIT
                                }
                                framingMode = next
                                glSurfaceViewRef?.setFramingMode(next)
                            }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                    )
                }
            }

            // 5-Point Anchor Lock Indicator (shows which framing point is locked)
            if (framingMode == FramingMode.SMART_PORTRAIT && lockThresholdPercent > 0) {
                Surface(
                    color = Color.Black.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (i in 0 until 5) {
                            val isActive = i == activeAnchorIndex
                            Box(
                                modifier = Modifier
                                    .size(if (isActive) 8.dp else 5.dp)
                                    .background(
                                        color = when {
                                            manualOverride && isActive -> Color(0xFFFFB74D)
                                            isActive -> Color(0xFF90CAF9)
                                            else -> Color.White.copy(alpha = 0.35f)
                                        },
                                        shape = CircleShape,
                                    )
                            )
                        }
                    }
                }
            }
        }

        // Buffering Indicator
        if (isBuffering && loadError == null) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // Error overlay
        loadError?.let { err ->
            Surface(
                color = Color.Black.copy(alpha = 0.85f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(text = err, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onBack) {
                        Text("Back")
                    }
                }
            }
        }

        // Interactive Player Controls HUD
        AnimatedVisibility(
            visible = showControls && loadError == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Black.copy(alpha = 0.55f),
                            0.28f to Color.Transparent,
                            0.72f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.72f),
                        )
                    ),
            ) {
                // Header with Back button & Video Title
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(top = 74.dp, start = 8.dp, end = 12.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = activeStream?.title ?: initialTitle,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = buildString {
                            val uploader = activeStream?.uploader?.ifBlank { null }
                                ?: initialUploader.ifBlank { null }
                            if (uploader != null) append(uploader)
                            activeStream?.resolution?.let { res ->
                                if (isNotEmpty()) append(" • ")
                                append(res)
                            }
                        }
                        if (subtitle.isNotEmpty()) {
                            Text(
                                text = subtitle,
                                color = Color.White.copy(alpha = 0.75f),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Center Transport Controls
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { seekToPosition(currentPositionMs - 10_000L) },
                        modifier = Modifier
                            .size(52.dp)
                            .background(Color.Black.copy(alpha = 0.5f), CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay10,
                            contentDescription = "Rewind 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }

                    IconButton(
                        onClick = {
                            userWantsPlay = !userWantsPlay
                            interactionNonce++
                        },
                        modifier = Modifier
                            .size(68.dp)
                            .background(Color.Black.copy(alpha = 0.65f), CircleShape)
                            .border(1.5.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                    ) {
                        Icon(
                            imageVector = if (userWantsPlay) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (userWantsPlay) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp),
                        )
                    }

                    IconButton(
                        onClick = { seekToPosition(currentPositionMs + 10_000L) },
                        modifier = Modifier
                            .size(52.dp)
                            .background(Color.Black.copy(alpha = 0.5f), CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Forward10,
                            contentDescription = "Forward 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }

                // Bottom Seekbar & Duration
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .fillMaxWidth(),
                ) {
                    val displayedPos = if (isScrubbing) scrubPositionMs else currentPositionMs
                    val totalDur = durationMs.coerceAtLeast(1L)
                    Slider(
                        value = (displayedPos.toFloat() / totalDur.toFloat()).coerceIn(0f, 1f),
                        onValueChange = { fraction ->
                            isScrubbing = true
                            scrubPositionMs = (fraction * totalDur).toLong()
                            interactionNonce++
                        },
                        onValueChangeFinished = {
                            val target = scrubPositionMs
                            isScrubbing = false
                            seekToPosition(target)
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatDuration(displayedPos),
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            text = "0.25x • No Audio • Face Debug",
                            color = Color.Yellow.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            text = if (durationMs > 0L) formatDuration(durationMs) else "--:--",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun prepareVideoOnlyPlayer(
    mainPlayer: ExoPlayer,
    stream: PlayableStream,
) {
    val dataSourceFactory = DefaultHttpDataSource.Factory()
    val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
        .createMediaSource(MediaItem.fromUri(stream.videoUrl))
    mainPlayer.volume = 0f
    mainPlayer.setPlaybackSpeed(FACE_DEBUG_SPEED)
    mainPlayer.setMediaSource(videoSource)
    mainPlayer.prepare()
    mainPlayer.playWhenReady = true
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
