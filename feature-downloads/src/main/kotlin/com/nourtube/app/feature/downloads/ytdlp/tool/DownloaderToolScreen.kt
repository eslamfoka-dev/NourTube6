package com.nourtube.app.feature.downloads.ytdlp.tool

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.nourtube.app.feature.downloads.R
import java.io.File

/**
 * شاشة أداة التنزيل بالتبويبات الخمسة: كامل/صوت/لقطة/صورة/فريمات (حصة Claude).
 *
 * Material 3 فقط، من غير أيقونات إضافية، واتجاه RTL يمشي مع إعدادات التطبيق.
 * النصوص عربية مباشرة هنا؛ وقت الدمج ينقلها المدير لملف strings لو ده نمط المشروع.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloaderToolScreen(
    viewModel: DownloaderToolViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.dl_tool_title), style = MaterialTheme.typography.headlineSmall)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.url,
                onValueChange = viewModel::onUrlChange,
                label = { Text(stringResource(R.string.dl_tool_url_label)) },
                placeholder = { Text(stringResource(R.string.dl_tool_url_placeholder)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = viewModel::analyze, enabled = !state.busy) {
                Text(if (state.isAnalyzing) "بيحلّل…" else "تحليل")
            }
        }

        state.media?.let { media ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(media.title, style = MaterialTheme.typography.titleMedium)
                    val meta = listOfNotNull(
                        media.siteName,
                        media.durationMs?.let { "المدة ${formatTimestampMs(it)}" },
                    ).joinToString(" • ")
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            // NourTube 6.1: محرر التايم لاين — الفيديو بيشتغل هنا بعد التحليل على طول.
            if (state.previewUrls.isNotEmpty()) {
                TimelineEditor(
                    urls = state.previewUrls,
                    userAgent = state.previewUserAgent,
                    knownDurationMs = media.durationMs,
                    selectionStartMs = state.selectionStartMs,
                    selectionEndMs = state.selectionEndMs,
                    busy = state.busy,
                    thumbs = state.timelineThumbs,
                    thumbsLoading = state.thumbsLoading,
                    onNeedThumbs = viewModel::loadTimelineThumbs,
                    onFrameHere = viewModel::extractFrameAtPosition,
                    onSetStart = viewModel::setSelectionStart,
                    onSetEnd = viewModel::setSelectionEnd,
                    onDownloadSelection = viewModel::downloadSelectionClip,
                    onFramesSelection = viewModel::extractFramesForSelection,
                )
            } else if (state.previewFailed) {
                Text(
                    stringResource(R.string.dl_tool_preview_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        ScrollableTabRow(selectedTabIndex = state.tab.ordinal) {
            DownloaderTab.entries.forEach { tab ->
                Tab(
                    selected = state.tab == tab,
                    onClick = { viewModel.selectTab(tab) },
                    text = { Text(tab.labelAr) },
                )
            }
        }

        when (state.tab) {
            DownloaderTab.FULL_VIDEO -> QualityPicker(
                title = "جودة الفيديو",
                qualities = state.videoQualities,
                selectedId = state.selectedQualityId,
                emptyText = "حلّل الرابط الأول عشان تظهر الجودات.",
                onSelect = viewModel::selectQuality,
            )
            DownloaderTab.AUDIO -> QualityPicker(
                title = "جودة الصوت",
                qualities = state.audioQualities,
                selectedId = state.selectedQualityId,
                emptyText = "حلّل الرابط الأول عشان تظهر جودات الصوت.",
                onSelect = viewModel::selectQuality,
            )
            DownloaderTab.CLIPS -> ClipsTab(state = state, viewModel = viewModel)
            DownloaderTab.FRAME_IMAGE -> Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "صورة واحدة من الفيديو عند لحظة تختارها.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = state.frameAtText,
                    onValueChange = viewModel::onFrameAtChange,
                    label = { Text(stringResource(R.string.dl_tool_frame_at_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DownloaderTab.FRAMES -> Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "الفيديو كله فريمات على فاصل ثابت.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.framesIntervalText,
                        onValueChange = viewModel::onFramesIntervalChange,
                        label = { Text(stringResource(R.string.dl_tool_frames_interval_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = state.framesMaxText,
                        onValueChange = viewModel::onFramesMaxChange,
                        label = { Text(stringResource(R.string.dl_tool_frames_max_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        state.errorMessage?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.error)
        }
        state.successMessage?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.primary)
        }

        if (state.isSubmitting) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(stringResource(R.string.dl_tool_running_hint))
            }
        }

        Button(
            onClick = viewModel::submit,
            enabled = !state.busy && state.media != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when (state.tab) {
                    DownloaderTab.FULL_VIDEO -> "تنزيل الفيديو كامل"
                    DownloaderTab.AUDIO -> "تنزيل الصوت بس"
                    DownloaderTab.CLIPS -> "تنزيل اللقطات"
                    DownloaderTab.FRAME_IMAGE -> "استخراج الصورة"
                    DownloaderTab.FRAMES -> "استخراج الفريمات"
                }
            )
        }
        if (state.media == null) {
            Text(
                "حلّل الرابط الأول عشان يتفعّل التنفيذ.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // NourTube 6: نتائج الاستخراج بتتعرض هنا في الأداة نفسها — آخر استخراج الأول،
        // وبعده كل المستخرجات المحفوظة. قبل كده ماكانش فيه أي عرض وكانت الملفات بتتدفن.
        if (state.latestResultImages.isNotEmpty()) {
            Text(stringResource(R.string.dl_tool_latest_result), style = MaterialTheme.typography.titleMedium)
            ExtractedImageGrid(paths = state.latestResultImages)
        }
        if (state.extractedImages.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.dl_tool_all_extracted),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = viewModel::refreshExtractedImages) {
                    Text(stringResource(R.string.dl_tool_refresh))
                }
            }
            ExtractedImageGrid(paths = state.extractedImages)
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** شبكة معاينة بسيطة (3 في الصف) لصور محلية — جوه عمود بيتمرر، فمن غير LazyGrid. */
@Composable
private fun ExtractedImageGrid(paths: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        paths.chunked(3).forEach { rowPaths ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                rowPaths.forEach { path ->
                    AsyncImage(
                        model = File(path),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f),
                    )
                }
                repeat(3 - rowPaths.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun QualityPicker(
    title: String,
    qualities: List<ToolQualityChoice>,
    selectedId: String?,
    emptyText: String,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (qualities.isEmpty()) {
            Text(emptyText, style = MaterialTheme.typography.bodyMedium)
        }
        qualities.forEach { quality ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = quality.id == selectedId,
                        onClick = { onSelect(quality.id) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = quality.id == selectedId,
                    onClick = { onSelect(quality.id) },
                )
                Column {
                    Text(quality.label)
                    quality.detail?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipsTab(state: DownloaderToolState, viewModel: DownloaderToolViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "لقطات من التايم لاين من غير تنزيل الفيديو كله. اكتب الأوقات زي 1:30.",
            style = MaterialTheme.typography.bodyMedium,
        )
        state.clips.forEachIndexed { index, clip ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = clip.startText,
                    onValueChange = { viewModel.updateClip(index, startText = it) },
                    label = { Text(stringResource(R.string.dl_tool_clip_from)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = clip.endText,
                    onValueChange = { viewModel.updateClip(index, endText = it) },
                    label = { Text(stringResource(R.string.dl_tool_clip_to)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { viewModel.removeClip(index) }) {
                    Text(stringResource(R.string.dl_tool_delete))
                }
            }
        }
        OutlinedButton(onClick = viewModel::addClip) {
            Text(stringResource(R.string.dl_tool_add_clip))
        }
        Text(stringResource(R.string.dl_tool_save_mode), style = MaterialTheme.typography.titleSmall)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ClipOutputModeUi.entries.forEach { mode ->
                FilterChip(
                    selected = state.clipOutputMode == mode,
                    onClick = { viewModel.selectClipOutputMode(mode) },
                    label = { Text(mode.labelAr) },
                )
            }
        }
    }
}
