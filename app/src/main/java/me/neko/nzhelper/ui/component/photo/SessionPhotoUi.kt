package me.neko.nzhelper.ui.component.photo

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.ui.component.dialog.CustomAppAlertDialog

private data class PhotoLoadState(
    val exists: Boolean = true,
    val bitmap: ImageBitmap? = null
)

@Composable
fun PhotoThumbnail(
    photoId: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    maxDecodeSide: Int = 512,
    cornerRadius: Dp = 12.dp,
    onClick: (() -> Unit)? = null,
    overlay: @Composable BoxScope.() -> Unit = {}
) {
    val context = LocalContext.current
    val version by SessionPhotoManager.photoVersion.collectAsState()
    val state by produceState(initialValue = PhotoLoadState(), photoId, version) {
        value = withContext(Dispatchers.IO) {
            PhotoLoadState(
                exists = SessionPhotoManager.photoFile(context, photoId).exists(),
                bitmap = SessionPhotoManager.loadBitmap(context, photoId, maxDecodeSide)
                    ?.asImageBitmap()
            )
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        val bitmap = state.bitmap
        when {
            bitmap != null -> Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize()
            )

            !state.exists -> Icon(
                Icons.Outlined.BrokenImage,
                contentDescription = "图片缺失",
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(28.dp)
            )
        }
        overlay()
    }
}

@Composable
fun PhotoGridEditor(
    photos: List<SessionPhoto>,
    onAddClick: () -> Unit,
    onRemove: (SessionPhoto) -> Unit,
    onPhotoClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
    maxPhotos: Int = SessionPhotoManager.MAX_PHOTOS_PER_SESSION
) {
    val tileCount = photos.size + if (photos.size < maxPhotos) 1 else 0
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        (0 until tileCount).chunked(3).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEach { index ->
                    if (index < photos.size) {
                        EditablePhotoTile(
                            photo = photos[index],
                            onClick = { onPhotoClick(index) },
                            onRemove = { onRemove(photos[index]) },
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                        )
                    } else {
                        AddPhotoTile(
                            onClick = onAddClick,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                        )
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun EditablePhotoTile(
    photo: SessionPhoto,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        PhotoThumbnail(
            photoId = photo.id,
            modifier = Modifier.fillMaxSize(),
            onClick = onClick
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = "移除图片",
                tint = Color.White,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun AddPhotoTile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Outlined.AddPhotoAlternate,
            contentDescription = "添加照片或视频",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(28.dp)
        )
    }
}

private val STRIP_FADE_WIDTH = 28.dp

@Composable
internal fun MediaStrip(
    photos: List<SessionPhoto>,
    videos: List<SessionVideo>,
    onMediaClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
    thumbnailSize: Dp = 72.dp,
    spacing: Dp = 8.dp
) {
    val media = remember(photos, videos) { sessionMedia(photos, videos) }
    if (media.isEmpty()) return
    val listState = rememberLazyListState()
    val canScrollBackward by remember {
        derivedStateOf { listState.canScrollBackward }
    }
    val canScrollForward by remember {
        derivedStateOf { listState.canScrollForward }
    }
    LazyRow(
        state = listState,
        modifier = modifier
            .height(thumbnailSize)
            .fillMaxWidth()
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                val fadeWidth = STRIP_FADE_WIDTH.toPx()
                if (canScrollBackward) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0f to Color.Black,
                                1f to Color.Transparent
                            ),
                            startX = 0f,
                            endX = fadeWidth
                        ),
                        size = Size(fadeWidth, size.height),
                        blendMode = BlendMode.DstOut
                    )
                }
                if (canScrollForward) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0f to Color.Transparent,
                                1f to Color.Black
                            ),
                            startX = size.width - fadeWidth,
                            endX = size.width
                        ),
                        topLeft = Offset(size.width - fadeWidth, 0f),
                        size = Size(fadeWidth, size.height),
                        blendMode = BlendMode.DstOut
                    )
                }
            },
        contentPadding = PaddingValues(horizontal = 0.dp),
        horizontalArrangement = Arrangement.spacedBy(spacing)
    ) {
        itemsIndexed(media, key = { _, item -> item.key }) { index, item ->
            MediaThumbnail(
                media = item,
                modifier = Modifier.size(thumbnailSize),
                onClick = { onMediaClick(index) }
            )
        }
    }
}

@Composable
internal fun MediaViewerDialog(
    photos: List<SessionPhoto>,
    videos: List<SessionVideo>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onDelete: ((SessionMedia) -> Unit)? = null
) {
    val media = remember(photos, videos) { sessionMedia(photos, videos) }
    if (media.isEmpty()) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val startPage = initialIndex.coerceIn(0, media.lastIndex)
    val pagerState = rememberPagerState(initialPage = startPage) { media.size }
    val currentPage = pagerState.currentPage.coerceIn(0, media.lastIndex)
    val currentItem = media[currentPage]
    var pendingDeletion by remember(media) { mutableStateOf<SessionMedia?>(null) }
    var zoomed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val thumbListState = rememberLazyListState()
    LaunchedEffect(currentPage, currentItem.key) {
        zoomed = false
        if (media.size > 1) {
            thumbListState.animateScrollToItem(currentPage)
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(color = Color.Black) {
            Box(modifier = Modifier.fillMaxSize()) {
                HorizontalPager(
                    state = pagerState,
                    key = { index -> media[index].key },
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = !zoomed
                ) { page ->
                    when (val item = media[page]) {
                        is SessionMedia.Photo -> ZoomablePhoto(
                            photoId = item.photo.id,
                            onZoomChanged = { isZoomed ->
                                if (page == pagerState.currentPage) zoomed = isZoomed
                            }
                        )
                        is SessionMedia.Video -> if (
                            page == currentPage && pendingDeletion == null
                        ) {
                            VideoPlayer(item.video)
                        }
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                    shape = MaterialTheme.shapes.extraLarge,
                    tonalElevation = 3.dp,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = "关闭",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (media.size > 1) {
                            Spacer(Modifier.width(4.dp))
                            LazyRow(
                                state = thumbListState,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                itemsIndexed(media, key = { _, item -> item.key }) { index, item ->
                                    val active = index == currentPage
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .alpha(if (active) 1f else 0.65f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .then(
                                                if (active) {
                                                    Modifier.border(
                                                        width = 2.dp,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        shape = RoundedCornerShape(8.dp)
                                                    )
                                                } else {
                                                    Modifier
                                                }
                                            )
                                    ) {
                                        MediaThumbnail(
                                            media = item,
                                            modifier = Modifier.fillMaxSize(),
                                            compact = true,
                                            cornerRadius = 6.dp,
                                            onClick = {
                                                scope.launch {
                                                    pagerState.animateScrollToPage(index)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = CircleShape
                        ) {
                            Text(
                                text = "${currentPage + 1}/${media.size}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                        if (onDelete != null) {
                            IconButton(
                                onClick = { pendingDeletion = currentItem },
                                enabled = !pagerState.isScrollInProgress
                            ) {
                                Icon(
                                    Icons.Outlined.DeleteOutline,
                                    contentDescription = if (currentItem is SessionMedia.Video) "删除当前视频" else "删除当前照片",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
        if (onDelete != null) {
            pendingDeletion?.let { item ->
                CustomAppAlertDialog(
                    onDismissRequest = { pendingDeletion = null },
                    iconVector = Icons.Outlined.DeleteOutline,
                    title = if (item is SessionMedia.Video) "删除这个视频？" else "删除这张照片？",
                    message = "删除后无法恢复。",
                    confirmText = "删除",
                    confirmIcon = Icons.Outlined.DeleteOutline,
                    dismissText = "取消",
                    onConfirm = {
                        if (media.size == 1) onDismiss()
                        onDelete(item)
                    }
                )
            }
        }
    }
}

@Composable
private fun ZoomablePhoto(
    photoId: String,
    onZoomChanged: (Boolean) -> Unit
) {
    var scale by remember(photoId) { mutableFloatStateOf(1f) }
    var offset by remember(photoId) { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    var animationJob by remember(photoId) { mutableStateOf<Job?>(null) }

    fun clampOffset(raw: Offset, targetScale: Float): Offset {
        val maxX = (boxSize.width * (targetScale - 1f) / 2f).coerceAtLeast(0f)
        val maxY = (boxSize.height * (targetScale - 1f) / 2f).coerceAtLeast(0f)
        return Offset(
            raw.x.coerceIn(-maxX, maxX),
            raw.y.coerceIn(-maxY, maxY)
        )
    }

    fun animateTransform(targetScale: Float, targetOffset: Offset) {
        animationJob?.cancel()
        val startScale = scale
        val startOffset = offset
        onZoomChanged(targetScale > 1.001f)
        animationJob = scope.launch {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
            ) { fraction, _ ->
                scale = androidx.compose.ui.util.lerp(startScale, targetScale, fraction)
                offset = lerp(startOffset, targetOffset, fraction)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(photoId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    animationJob?.cancel()
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        val shouldHandle = scale > 1.001f || pressedCount >= 2
                        if (shouldHandle) {
                            if (zoomChange != 1f || panChange != Offset.Zero) {
                                val newScale = (scale * zoomChange).coerceIn(1f, 5f)
                                offset = if (newScale <= 1.001f) {
                                    Offset.Zero
                                } else {
                                    clampOffset(offset + panChange, newScale)
                                }
                                scale = newScale
                                onZoomChanged(newScale > 1.001f)
                                event.changes.forEach { change ->
                                    if (change.positionChanged()) change.consume()
                                }
                            }
                        }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            }
            .pointerInput(photoId) {
                detectTapGestures(
                    onDoubleTap = { tap ->
                        if (scale > 1.001f) {
                            animateTransform(1f, Offset.Zero)
                        } else {
                            val targetScale = 2.5f
                            val centered = Offset(
                                (boxSize.width / 2f - tap.x) * (targetScale - 1f),
                                (boxSize.height / 2f - tap.y) * (targetScale - 1f)
                            )
                            animateTransform(targetScale, clampOffset(centered, targetScale))
                        }
                    }
                )
            }
    ) {
        PhotoThumbnail(
            photoId = photoId,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            contentScale = ContentScale.Fit,
            maxDecodeSide = 2048,
            cornerRadius = 0.dp
        )
    }
}
