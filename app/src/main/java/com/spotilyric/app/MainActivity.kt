package com.spotilyric.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.TextUtils
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.palette.graphics.Palette
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { SpotiLyricTheme { SpotiLyricApp() } }
    }
}

@Composable
private fun SpotiLyricTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Color(0xFF121214),
            surface = Color(0xFF121214),
            primary = Color.White,
            onPrimary = Color.Black,
            onBackground = Color.White,
            onSurface = Color.White,
        ),
        content = content,
    )
}

@Composable
fun SpotiLyricApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasNotificationAccess by remember { mutableStateOf(isNotificationServiceEnabled(context)) }
    var startOverlayWhenAllowed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        SyncOffsetStore.initialize(context)
        LyricsRepository.initialize(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationAccess = isNotificationServiceEnabled(context)
                if (hasNotificationAccess) {
                    NotificationListenerService.requestRebind(
                        ComponentName(context, SpotifyMediaListenerService::class.java),
                    )
                }
                if (startOverlayWhenAllowed && Settings.canDrawOverlays(context)) {
                    FloatingLyricsService.start(context)
                    startOverlayWhenAllowed = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF121214)) {
        if (hasNotificationAccess) {
            LyricsScreen(
                onRequestOverlay = {
                    if (Settings.canDrawOverlays(context)) {
                        FloatingLyricsService.start(context)
                    } else {
                        startOverlayWhenAllowed = true
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    }
                },
                onStopOverlay = { FloatingLyricsService.stop(context) },
            )
        } else {
            PermissionScreen {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
    }
}

@Composable
private fun PermissionScreen(onOpenSettings: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF27334C), Color(0xFF121214)),
                    center = Offset(180f, 120f),
                    radius = 900f,
                ),
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Text("♪", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(22.dp))
            Text("SpotiLyric", fontSize = 29.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Spotify의 현재 곡과 재생 위치를 읽으려면\n알림 접근 권한이 필요합니다.",
                color = Color.White.copy(alpha = 0.64f),
                fontSize = 15.sp,
                lineHeight = 23.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(30.dp))
            Button(
                onClick = onOpenSettings,
                colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text("알림 접근 허용하기", color = Color.Black, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = "스위치가 비활성화되어 있다면 앱 정보의 우측 상단 메뉴에서\n‘제한된 설정 허용’을 먼저 켜 주세요.",
                color = Color.White.copy(alpha = 0.36f),
                fontSize = 12.sp,
                lineHeight = 18.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun LyricsScreen(
    onRequestOverlay: () -> Unit,
    onStopOverlay: () -> Unit,
) {
    val mediaState by MediaStateHolder.state.collectAsStateWithLifecycle()
    val isOverlayRunning by OverlayStateHolder.isRunning.collectAsStateWithLifecycle()
    val syncOffsetMs by SyncOffsetStore.offsetMs.collectAsStateWithLifecycle()
    var lyricsResult by remember(mediaState.title, mediaState.artist, mediaState.album) {
        mutableStateOf<LyricsResult?>(null)
    }
    var isLoading by remember(mediaState.title, mediaState.artist, mediaState.album) {
        mutableStateOf(mediaState.title.isNotBlank())
    }
    val position = remember { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var retryKey by remember { mutableIntStateOf(0) }
    var paletteColors by remember { mutableStateOf(defaultPalette) }

    LaunchedEffect(mediaState.albumArt) {
        paletteColors = withContext(Dispatchers.Default) { extractPaletteColors(mediaState.albumArt) }
    }

    LaunchedEffect(mediaState.title, mediaState.artist, mediaState.album, mediaState.durationMs, retryKey) {
        if (mediaState.title.isBlank()) {
            lyricsResult = null
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        lyricsResult = LyricsRepository.fetchSyncedLyrics(
            trackName = mediaState.title,
            artistName = mediaState.artist,
            albumName = mediaState.album,
            durationMs = mediaState.durationMs,
        )
        isLoading = false
    }

    LaunchedEffect(mediaState, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            position.longValue = mediaState.interpolatedPositionMs()
            if (mediaState.isPlaying) while (isActive) {
                withFrameNanos { position.longValue = mediaState.interpolatedPositionMs() }
            }
        }
    }

    val synchronized = lyricsResult as? LyricsResult.Synced
    val lines = synchronized?.lines.orEmpty()
    val plain = synchronized?.hasTiming == false
    val activeIndex by remember(lines, syncOffsetMs, plain) {
        derivedStateOf {
            if (plain) -1 else {
                val playbackMs = position.longValue + syncOffsetMs
                val index = lines.binarySearchBy(playbackMs) { it.startTimeMs }
                if (index >= 0) index else -index - 2
            }
        }
    }
    val listState = rememberLazyListState()

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121214))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        val compact = maxWidth > maxHeight && maxHeight < 620.dp
        val centerPadding = (maxHeight / 2 - 16.dp).coerceAtLeast(0.dp)

        StaticAlbumBackground(paletteColors)

        when {
            mediaState.title.isBlank() -> GuideMessage(
                title = "재생 중인 곡이 없습니다",
                detail = "Spotify에서 음악을 재생하면\n가사가 자동으로 표시됩니다.",
            )
            isLoading -> GuideMessage("가사를 불러오는 중", "저장된 가사와 온라인 소스를 확인하고 있습니다.")
            lyricsResult is LyricsResult.Instrumental -> GuideMessage("연주곡입니다", "등록된 보컬 가사가 없습니다.")
            lyricsResult is LyricsResult.NotFound -> GuideMessage(
                title = "가사를 찾지 못했습니다",
                detail = "곡 버전이나 제목 표기가 다를 수 있습니다.",
                actionLabel = "다시 찾기",
                onAction = { retryKey++ },
            )
            lyricsResult is LyricsResult.Failed -> GuideMessage(
                title = "가사를 불러오지 못했습니다",
                detail = (lyricsResult as LyricsResult.Failed).message,
                actionLabel = "다시 시도",
                onAction = { retryKey++ },
            )
            lines.isNotEmpty() -> {
                LaunchedEffect(activeIndex, lines, maxHeight) {
                    if (activeIndex !in lines.indices) return@LaunchedEffect
                    if (listState.layoutInfo.visibleItemsInfo.none { it.index == activeIndex }) {
                        listState.animateScrollToItem(activeIndex)
                    }
                    val layout = listState.layoutInfo
                    val row = layout.visibleItemsInfo.firstOrNull { it.index == activeIndex } ?: return@LaunchedEffect
                    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                    listState.animateScrollBy(row.offset + row.size / 2f - center)
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        start = 24.dp,
                        top = if (plain) 74.dp else centerPadding,
                        end = 24.dp,
                        bottom = if (plain) 120.dp else centerPadding,
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 17.dp else (maxHeight * 0.044f).coerceIn(19.dp, 33.dp)),
                    modifier = Modifier.align(Alignment.Center).widthIn(max = 768.dp).fillMaxSize(),
                ) {
                    itemsIndexed(
                        items = lines,
                        key = { index, line -> "${line.startTimeMs}-$index" },
                    ) { index, line ->
                        val isActive = index == activeIndex
                        val distance = if (activeIndex >= 0) abs(index - activeIndex) else Int.MAX_VALUE
                        LyricRow(
                            line = line,
                            isActive = isActive,
                            distance = distance,
                            position = position,
                            syncOffsetMs = syncOffsetMs,
                            plain = plain,
                            compact = compact,
                            onClick = { MediaStateHolder.seekTo(line.startTimeMs - syncOffsetMs) },
                        )
                    }
                }
            }
        }

        TopTrackHeader(
            state = mediaState,
            isOverlayRunning = isOverlayRunning,
            compact = compact,
            onOverlayClick = if (isOverlayRunning) onStopOverlay else onRequestOverlay,
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 768.dp),
        )
        BottomControls(
            mediaState = mediaState,
            position = position,
            compact = compact,
            modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = 768.dp),
        )
    }
}

private val defaultPalette = listOf(Color(0xFF74424B), Color(0xFF2F405E))

@Composable
private fun StaticAlbumBackground(colors: List<Color>) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Color(0xFF121214))
        drawOrb(colors[0].copy(alpha = 0.34f), Offset(size.width * 0.12f, size.height * 0.16f), size.width * 0.9f)
        drawOrb(colors[1].copy(alpha = 0.31f), Offset(size.width * 0.9f, size.height * 0.72f), size.width * 0.96f)
        drawRect(Color(0xFF09090B).copy(alpha = 0.28f))
    }
}

private fun DrawScope.drawOrb(color: Color, center: Offset, radius: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(color, color.copy(alpha = color.alpha * 0.28f), Color.Transparent),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
}

@Composable
private fun TopTrackHeader(
    state: NowPlayingState,
    isOverlayRunning: Boolean,
    compact: Boolean,
    onOverlayClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xC8121214), Color.Transparent)))
            .padding(horizontal = if (compact) 18.dp else 20.dp, vertical = if (compact) 8.dp else 13.dp),
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 38.dp else 44.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Color.White.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            state.albumArt?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "앨범 아트",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } ?: Text("♪", color = Color.White.copy(alpha = 0.48f), fontSize = 20.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.title.ifBlank { "재생 중인 곡 없음" },
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = state.artist.ifBlank { "Spotify" },
                color = Color.White.copy(alpha = 0.50f),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onOverlayClick, contentPadding = PaddingValues(horizontal = 9.dp)) {
            Text(
                text = if (isOverlayRunning) "플로팅 끄기" else "플로팅",
                color = Color.White.copy(alpha = if (isOverlayRunning) 0.96f else 0.62f),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun LyricRow(
    line: LyricLine,
    isActive: Boolean,
    distance: Int,
    position: LongState,
    syncOffsetMs: Long,
    plain: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (isActive || plain) 1f else 0.97f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 180f),
        label = "lyricScale",
    )
    val rowAlpha by animateFloatAsState(
        targetValue = when {
            isActive -> 1f
            plain -> 0.86f
            distance == 1 -> 0.43f
            distance == 2 -> 0.25f
            else -> 0.14f
        },
        label = "lyricAlpha",
    )
    val blurRadius = when {
        isActive || plain -> 0.dp
        distance == 1 -> 0.5.dp
        distance == 2 -> 1.5.dp
        else -> 2.5.dp
    }
    val style = TextStyle(
            fontSize = if (isActive) {
                if (compact) 32.sp else 38.sp
            } else {
                if (compact) 22.sp else 27.sp
            },
            fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.Bold,
            lineHeight = if (isActive) {
                if (compact) 39.sp else 47.sp
            } else {
                if (compact) 29.sp else 35.sp
            },
            letterSpacing = (-0.5).sp,
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 0.5f)
            }
            .alpha(rowAlpha)
            .blur(blurRadius)
            .then(if (plain) Modifier else Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )),
    ) {
        Text(line.text, style = style, color = if (isActive) Color.White.copy(alpha = 0.38f) else Color.White)
        if (isActive) {
            Text(
                text = line.text,
                style = style,
                color = Color.White,
                modifier = Modifier.matchParentSize().clearAndSetSemantics {}
                    .drawWithContent {
                        val span = (line.endTimeMs - line.startTimeMs).coerceAtLeast(1L)
                        val progress = ((position.longValue + syncOffsetMs - line.startTimeMs).toFloat() / span)
                            .coerceIn(0f, 1f)
                        clipRect(right = size.width * progress) { this@drawWithContent.drawContent() }
                    },
            )
        }
    }
}

@Composable
private fun BottomControls(
    mediaState: NowPlayingState,
    position: LongState,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val duration = mediaState.durationMs
    val canSeek = duration > 0L
    var scrubFraction by remember(mediaState.title, mediaState.artist, duration) { mutableFloatStateOf(-1f) }
    var pendingSeekMs by remember(mediaState.title, mediaState.artist, duration) { mutableLongStateOf(-1L) }
    LaunchedEffect(pendingSeekMs) {
        if (pendingSeekMs >= 0) {
            delay(450L)
            pendingSeekMs = -1L
        }
    }
    fun seek(fraction: Float) {
        if (!canSeek) return
        pendingSeekMs = (fraction.coerceIn(0f, 1f) * duration).toLong()
        scrubFraction = -1f
        MediaStateHolder.seekTo(pendingSeekMs)
    }
    val seekAction by rememberUpdatedState<(Float) -> Unit>(::seek)
    fun displayPosition(): Long = when {
        scrubFraction >= 0f -> (scrubFraction * duration).toLong()
        pendingSeekMs >= 0L -> pendingSeekMs
        else -> position.longValue
    }
    val elapsedSeconds by remember(position, mediaState.title, mediaState.artist, duration) {
        derivedStateOf { displayPosition() / 1000L }
    }
    val trackInput = if (canSeek) {
        Modifier.pointerInput(mediaState.title, mediaState.artist, duration) {
            detectTapGestures { seekAction(it.x / size.width) }
        }.pointerInput(mediaState.title, mediaState.artist, duration) {
            detectDragGestures(
                onDragStart = { scrubFraction = (it.x / size.width).coerceIn(0f, 1f) },
                onDragEnd = { seekAction(scrubFraction) },
                onDragCancel = { scrubFraction = -1f },
            ) { change, _ ->
                scrubFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                change.consume()
            }
        }.semantics {
            contentDescription = "재생 위치"
            progressBarRangeInfo = ProgressBarRangeInfo(
                (displayPosition().toFloat() / duration).coerceIn(0f, 1f), 0f..1f,
            )
            setProgress { seekAction(it); true }
        }
    } else Modifier

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE8121214))))
            .padding(horizontal = if (compact) 20.dp else 24.dp, vertical = if (compact) 4.dp else 10.dp),
    ) {
        Canvas(Modifier.fillMaxWidth().height(20.dp).then(trackInput)) {
            val y = size.height / 2f
            val stroke = 2.dp.toPx()
            val fraction = if (canSeek) (displayPosition().toFloat() / duration).coerceIn(0f, 1f) else 0f
            drawLine(Color.White.copy(alpha = 0.23f), Offset(0f, y), Offset(size.width, y), stroke, StrokeCap.Round)
            if (fraction > 0f) {
                val end = Offset(size.width * fraction, y)
                drawLine(Color.White, Offset(0f, y), end, stroke, StrokeCap.Round)
                if (scrubFraction >= 0f) drawCircle(Color.White, 4.dp.toPx(), end)
            }
        }
        if (!compact && canSeek) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTime(elapsedSeconds * 1000L), color = Color.White.copy(alpha = 0.39f), fontSize = 11.sp,
                    style = TextStyle(fontFeatureSettings = "tnum"))
                Text(formatTime(duration), color = Color.White.copy(alpha = 0.39f), fontSize = 11.sp,
                    style = TextStyle(fontFeatureSettings = "tnum"))
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(if (compact) 22.dp else 28.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = if (compact) 0.dp else 4.dp),
        ) {
            val enabled = mediaState.title.isNotBlank()
            PlayerButton(PlayerIcon.Previous, "이전 곡", enabled, compact) { MediaStateHolder.skipPrevious() }
            PlayerButton(
                if (mediaState.isPlaying) PlayerIcon.Pause else PlayerIcon.Play,
                if (mediaState.isPlaying) "일시정지" else "재생", enabled, compact,
            ) {
                MediaStateHolder.togglePlayback()
            }
            PlayerButton(PlayerIcon.Next, "다음 곡", enabled, compact) { MediaStateHolder.skipNext() }
        }
    }
}

private enum class PlayerIcon(pathData: String) {
    Previous("M6 5h2v14H6V5Zm3.5 7L19 5.5v13L9.5 12Z"),
    Play("M8 5L19 12L8 19Z"),
    Pause("M7 5h4v14H7V5Zm6 0h4v14h-4V5Z"),
    Next("M16 5h2v14h-2V5ZM5 5.5 14.5 12 5 18.5v-13Z");

    val path = PathParser().parsePathString(pathData).toPath()
}

@Composable
private fun PlayerButton(icon: PlayerIcon, label: String, enabled: Boolean, compact: Boolean, onClick: () -> Unit) {
    val primary = icon == PlayerIcon.Play || icon == PlayerIcon.Pause
    val touchSize = if (primary) 46.dp else 40.dp
    Box(
        modifier = Modifier
            .size(if (compact) touchSize - 6.dp else touchSize)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(if (primary) 29.dp else 21.dp)) {
            val factor = size.width / 24f
            scale(factor, factor, pivot = Offset.Zero) {
                drawPath(icon.path, Color.White.copy(alpha = if (!enabled) 0.25f else if (primary) 1f else 0.72f))
            }
        }
    }
}

@Composable
private fun GuideMessage(
    title: String,
    detail: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = Color.White.copy(alpha = 0.74f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(detail, color = Color.White.copy(alpha = 0.44f), fontSize = 14.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onAction) { Text(actionLabel, color = Color.White) }
            }
        }
    }
}

private fun extractPaletteColors(bitmap: Bitmap?): List<Color> {
    if (bitmap == null) return defaultPalette
    val palette = runCatching { Palette.from(bitmap).resizeBitmapArea(12_000).generate() }.getOrNull()
        ?: return defaultPalette
    return listOf(
        Color(palette.getMutedColor(palette.getDominantColor(0xFF74424B.toInt()))),
        Color(palette.getDarkVibrantColor(palette.getDarkMutedColor(0xFF2F405E.toInt()))),
    )
}

private fun formatTime(timeMs: Long): String {
    val totalSeconds = timeMs.coerceAtLeast(0L) / 1_000L
    return "%d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
}

private fun isNotificationServiceEnabled(context: Context): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
    if (TextUtils.isEmpty(flat)) return false
    return flat.split(':').any { name ->
        ComponentName.unflattenFromString(name)?.packageName == context.packageName
    }
}
