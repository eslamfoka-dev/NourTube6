package com.nourtube.app.feature.downloads.ytdlp.tool

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil3.compose.AsyncImage
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlin.math.abs
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.nourtube.app.feature.downloads.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * محرر التايم لاين (NourTube 6.1 — طلب إسلام 2026-12-30): بعد تحليل الرابط، الفيديو نفسه
 * بيشتغل هنا: تشغيل/إيقاف عادي، تقديم وترجيع، وزوم بيكبّر الشريط لحد ما الثانية الواحدة
 * تبقى واسعة وتقدر تقف على فريم بعينه (أزرار فريم قبل/بعد + عداد فريمات).
 *
 * الأزرار بتشتغل على موضع المشغّل الحالي: «صورة هنا» تلقط فريم اللحظة، و«من هنا/إلى هنا»
 * بيعلّموا بداية ونهاية جزء يتنزّل لقطة أو يتاخد منه فريمات — من غير كتابة أرقام في خانات.
 */
@OptIn(ExperimentalLayoutApi::class, FlowPreview::class)
@Composable
fun TimelineEditor(
    urls: List<String>,
    userAgent: String?,
    knownDurationMs: Long?,
    selectionStartMs: Long?,
    selectionEndMs: Long?,
    busy: Boolean,
    thumbs: List<DownloaderToolGateway.TimelineThumb>,
    thumbsLoading: Boolean,
    onNeedThumbs: (Long, Long, Int) -> Unit,
    onFrameHere: (Long) -> Unit,
    onSetStart: (Long) -> Unit,
    onSetEnd: (Long) -> Unit,
    onDownloadSelection: () -> Unit,
    onFramesSelection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(urls) {
        ExoPlayer.Builder(context).build().apply {
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent ?: DEFAULT_PREVIEW_USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
            val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
            val sources = urls.map { url ->
                ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(url))
            }
            val source = if (sources.size > 1) {
                MergingMediaSource(*sources.toTypedArray())
            } else {
                sources.first()
            }
            setMediaSource(source)
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }

    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(knownDurationMs ?: 0L) }
    var isPlaying by remember { mutableStateOf(false) }
    var fps by remember { mutableIntStateOf(DEFAULT_FPS) }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            if (player.duration > 0) durationMs = player.duration
            isPlaying = player.isPlaying
            player.videoFormat?.frameRate?.let { rate ->
                if (rate > 0f) fps = rate.roundToInt().coerceIn(1, 120)
            }
            delay(150)
        }
    }

    // الزوم: 1 = الفيديو كله في الشريط، وبيكبر لحد ما الشريط الدقيق يعرض ثانية واحدة.
    var zoom by remember { mutableFloatStateOf(1f) }

    // NourTube 6.2: طلب فريمات الشريط المصغر للمدى الظاهر — بعد ما السحب يقف 700ms بس،
    // عشان السحب المستمر ميولّعش توليد ورا توليد.
    LaunchedEffect(player) {
        snapshotFlow { positionMs to zoom }
            .debounce(700)
            .collect { (pos, z) ->
                val total = durationMs
                if (total > 0L) {
                    val win = (total / z.toDouble()).roundToLong().coerceIn(1_000L, total)
                    val start = (pos - win / 2).coerceIn(0L, total - win)
                    onNeedThumbs(start, start + win, THUMB_COUNT)
                }
            }
    }
    val totalMs = durationMs.coerceAtLeast(0L)
    val windowMs = if (totalMs > 0L) {
        (totalMs / zoom.toDouble()).roundToLong().coerceIn(1_000L, totalMs)
    } else {
        0L
    }
    val windowStart = if (totalMs > windowMs) {
        (positionMs - windowMs / 2).coerceIn(0L, totalMs - windowMs)
    } else {
        0L
    }
    val windowEnd = windowStart + windowMs
    val frameStepMs = 1000.0 / fps
    val frameInSecond = ((positionMs % 1000L) * fps / 1000L).toInt()

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.dl_tool_timeline_title),
                style = MaterialTheme.typography.titleMedium,
            )
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = false
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { if (isPlaying) player.pause() else player.play() },
                ) {
                    Text(
                        if (isPlaying) stringResource(R.string.dl_tool_pause)
                        else stringResource(R.string.dl_tool_play)
                    )
                }
                Text(
                    "${formatTimestampMs(positionMs)}.${(positionMs % 1000L) / 10} · " +
                        "${stringResource(R.string.dl_tool_frame_word)} $frameInSecond/$fps",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (totalMs > 0L) {
                    Text(
                        "/ ${formatTimestampMs(totalMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (totalMs > 0L) {
                Slider(
                    value = positionMs.toFloat(),
                    onValueChange = { player.seekTo(it.toLong()) },
                    valueRange = 0f..totalMs.toFloat(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.dl_tool_zoom))
                    Slider(
                        value = zoom,
                        onValueChange = { zoom = it },
                        valueRange = 1f..60f,
                        modifier = Modifier.weight(1f),
                    )
                    Text("${zoom.roundToInt()}x")
                }
                if (zoom > 1f && windowMs > 0L) {
                    // الشريط الدقيق: بيتحرك حوالين موضعك الحالي بس، عشان تقف على الفريم بالظبط.
                    Slider(
                        value = positionMs.toFloat(),
                        onValueChange = { player.seekTo(it.toLong()) },
                        valueRange = windowStart.toFloat()..windowEnd.toFloat(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            player.pause()
                            player.seekTo((positionMs - frameStepMs).roundToLong().coerceAtLeast(0L))
                        },
                    ) { Text(stringResource(R.string.dl_tool_prev_frame)) }
                    OutlinedButton(
                        onClick = {
                            player.pause()
                            player.seekTo(
                                (positionMs + frameStepMs).roundToLong()
                                    .coerceAtMost(totalMs)
                            )
                        },
                    ) { Text(stringResource(R.string.dl_tool_next_frame)) }
                }
                // NourTube 6.2: شريط الفريمات المصغر — كل فريم وصورة قدام عينك زي برامج
                // المونتاج، ودوسة على أي فريم تنقلك لعنده.
                TimelineFilmstrip(
                    thumbs = thumbs,
                    loading = thumbsLoading,
                    positionMs = positionMs,
                    onSeek = { player.seekTo(it) },
                )
            }
            // FlowRow مش Row: بـRow ثابت «إلى هنا» كانت بتتفعص عموديًا على الشاشات الضيقة
            // (بلاغ إسلام من تجربة 6.1) — هنا الأزرار بتنزل سطر جديد بدل ما تتكسر.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { onFrameHere(positionMs) },
                    enabled = !busy,
                ) { Text(stringResource(R.string.dl_tool_frame_here)) }
                OutlinedButton(
                    onClick = { onSetStart(positionMs) },
                    enabled = !busy,
                ) { Text(stringResource(R.string.dl_tool_from_here)) }
                OutlinedButton(
                    onClick = { onSetEnd(positionMs) },
                    enabled = !busy,
                ) { Text(stringResource(R.string.dl_tool_to_here)) }
            }
            if (selectionStartMs != null || selectionEndMs != null) {
                val selectionText = listOfNotNull(
                    selectionStartMs?.let { "${stringResource(R.string.dl_tool_clip_from)} ${formatTimestampMs(it)}" },
                    selectionEndMs?.let { "${stringResource(R.string.dl_tool_clip_to)} ${formatTimestampMs(it)}" },
                ).joinToString(" · ")
                Text(
                    "${stringResource(R.string.dl_tool_selection)}: $selectionText",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (selectionStartMs != null && selectionEndMs != null && selectionEndMs > selectionStartMs) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onDownloadSelection,
                        enabled = !busy,
                    ) { Text(stringResource(R.string.dl_tool_download_selection)) }
                    Button(
                        onClick = onFramesSelection,
                        enabled = !busy,
                    ) { Text(stringResource(R.string.dl_tool_frames_selection)) }
                }
            }
        }
    }
}

/**
 * شريط الفريمات المصغر (NourTube 6.2): صف أفقي بصورة كل فريم ووقته تحته، والفريم اللي
 * المشغّل واقف عنده مميز بحد، والشريط بيتحرك مع التشغيل عشان الفريم الحالي يفضل باين.
 */
@Composable
private fun TimelineFilmstrip(
    thumbs: List<DownloaderToolGateway.TimelineThumb>,
    loading: Boolean,
    positionMs: Long,
    onSeek: (Long) -> Unit,
) {
    if (thumbs.isEmpty()) {
        if (loading) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
                Text(
                    stringResource(R.string.dl_tool_thumbs_loading),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else {
            Text(
                stringResource(R.string.dl_tool_thumbs_hint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        return
    }
    val interval = if (thumbs.size > 1) thumbs[1].atMs - thumbs[0].atMs else 1_000L
    val nearestIndex = thumbs.indices.minByOrNull { abs(thumbs[it].atMs - positionMs) } ?: 0
    val listState = rememberLazyListState()
    LaunchedEffect(nearestIndex) {
        runCatching { listState.animateScrollToItem(nearestIndex) }
    }
    LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        items(thumbs, key = { it.atMs }) { thumb ->
            val isCurrent = abs(thumb.atMs - positionMs) <= interval / 2
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AsyncImage(
                    model = thumb.path,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(width = 76.dp, height = 44.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .then(
                            if (isCurrent) {
                                Modifier.border(
                                    2.dp,
                                    MaterialTheme.colorScheme.primary,
                                    RoundedCornerShape(4.dp),
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clickable { onSeek(thumb.atMs) },
                )
                Text(
                    formatTimestampMs(thumb.atMs),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

private const val THUMB_COUNT = 24
private const val DEFAULT_FPS = 30
private const val DEFAULT_PREVIEW_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
