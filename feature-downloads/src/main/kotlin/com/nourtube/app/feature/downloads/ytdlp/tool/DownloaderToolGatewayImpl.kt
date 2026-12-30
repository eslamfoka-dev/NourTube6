package com.nourtube.app.feature.downloads.ytdlp.tool

import android.content.Context
import com.nourtube.app.feature.downloads.DownloadKind
import com.nourtube.app.feature.downloads.DownloadRegistry
import com.nourtube.app.feature.downloads.ytdlp.LinkAnalyzer
import com.nourtube.app.feature.downloads.ytdlp.LinkDownloadQueue
import com.nourtube.app.feature.downloads.ytdlp.LinkHistory
import com.nourtube.app.ytdlp.AnalyzedMedia
import com.nourtube.app.ytdlp.ClipDownloadRequest
import com.nourtube.app.ytdlp.ClipEngine
import com.nourtube.app.ytdlp.ClipOutputMode
import com.nourtube.app.ytdlp.ClipRange
import com.nourtube.app.ytdlp.FrameSource
import com.nourtube.app.ytdlp.QualityOption
import com.nourtube.app.ytdlp.YtDlpException
import com.nourtube.app.ytdlp.YtDlpFailure
import dagger.Binds
import dagger.Module
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * تنفيذ [DownloaderToolGateway] على عقود التطبيق الحقيقية (دمج Muse 1):
 *
 * - التحليل: [LinkAnalyzer] نفسه بتاع شاشة «تحميل من رابط»، والرابط بيتسجل في [LinkHistory]
 *   زي ما الشاشة الأصلية بتعمل بالظبط (تسجيل عند الفتح، وإثراء بعد النجاح).
 * - الفيديو الكامل/الصوت: [LinkDownloadQueue.enqueue] — جوب WorkManager حقيقي بيظهر في
 *   «ملفاتي» بحالته وتقدّمه.
 * - اللقطات والصور والفريمات: [ClipEngine] بيشتغل in-process جوه التطبيق (مش WorkManager)،
 *   فتسجيله في [DownloadRegistry] بيتم بـUUID عشوائي جديد — دي v1: الصف بيظهر في «ملفاتي»
 *   بالنوع الصح (CLIP/IMAGE/FRAMES)، لكن البحث عن حالة حية بالـworkId مش هيلاقي WorkManager
 *   work وراه. المخرجات نفسها بتتحفظ في مجلد الأداة تحت ملفات التطبيق الخارجية.
 *
 * الشاشة بتتعامل بـ[ToolQualityChoice.id] بس؛ المرجع الحقيقي ([AnalyzedMedia] و[QualityOption])
 * بيتحفظ هنا وقت التحليل ويتستعاد بالـid.
 */
@Singleton
/** أقصى مدى لمصغرات التايم لاين يتنزّل كجزء محلي (5 دقايق)؛ الأوسع من كده بيقرا من الرابط. */
private const val SECTION_THUMBS_MAX_MS = 300_000L

class DownloaderToolGatewayImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val analyzer: LinkAnalyzer,
    private val downloads: LinkDownloadQueue,
    private val clipEngine: ClipEngine,
    private val registry: DownloadRegistry,
    private val linkHistory: LinkHistory,
) : DownloaderToolGateway {

    /** آخر تحليل لكل رابط مصدر: الوسائط الحقيقية وخياراتها مفهرسة بمعرّف الاختيار. */
    private val resolvedMedia = ConcurrentHashMap<String, AnalyzedMedia>()
    private val resolvedOptions = ConcurrentHashMap<String, QualityOption>()

    override suspend fun analyze(url: String): DownloaderToolGateway.Analysis {
        linkHistory.record(url)
        val media = try {
            analyzer.analyze(url)
        } catch (e: YtDlpException) {
            throw Exception(arabicMessage(e.failure))
        }
        linkHistory.record(url, media.title, media.site, media.thumbnailUrl)
        resolvedMedia[media.sourceUrl] = media
        val choices = media.options.mapIndexed { index, option ->
            // formatSelector + label قد يتكررا بين صيغ مختلفة لنفس الجودة؛ الفهرس بيضمن الفرادة.
            val id = "${option.formatSelector}|${option.label}|$index"
            resolvedOptions[id] = option
            ToolQualityChoice(
                id = id,
                label = option.label,
                isAudioOnly = option.kind == QualityOption.Kind.AUDIO,
                detail = optionDetail(option),
            )
        }
        return DownloaderToolGateway.Analysis(
            media = ToolMediaSummary(
                title = media.title,
                sourceUrl = media.sourceUrl,
                durationMs = media.durationSeconds?.times(1000L),
                thumbnailUrl = media.thumbnailUrl,
                siteName = media.site,
            ),
            qualities = choices,
        )
    }

    override suspend fun enqueueFullVideo(media: ToolMediaSummary, quality: ToolQualityChoice): String {
        val (realMedia, option) = resolve(media, quality)
        return downloads.enqueue(realMedia, option)
    }

    override suspend fun enqueueAudio(media: ToolMediaSummary, quality: ToolQualityChoice): String {
        val (realMedia, option) = resolve(media, quality)
        return downloads.enqueue(realMedia, option)
    }

    override suspend fun downloadClips(
        media: ToolMediaSummary,
        quality: ToolQualityChoice?,
        ranges: List<ClipRangeMs>,
        mode: ClipOutputModeUi,
    ): String {
        val realMedia = resolvedMedia[media.sourceUrl]
            ?: throw Exception("حلّل الرابط من جديد عشان نكمل.")
        val option = quality?.let { resolvedOptions[it.id] } ?: bestVideoOption(realMedia)
        val request = ClipDownloadRequest.from(
            media = realMedia,
            option = option,
            ranges = ranges.map { ClipRange(it.startMs, it.endMs) },
            mode = when (mode) {
                ClipOutputModeUi.SEPARATE -> ClipOutputMode.SEPARATE
                ClipOutputModeUi.MERGED -> ClipOutputMode.MERGED
                ClipOutputModeUi.SEPARATE_AND_MERGED -> ClipOutputMode.SEPARATE_AND_MERGED
            },
        )
        val workDir = File(toolDir(), "jimmi-clips/${System.currentTimeMillis()}")
        try {
            clipEngine.downloadClips(request, workDir, "jimmi-clips-${UUID.randomUUID()}")
        } catch (e: YtDlpException) {
            throw Exception(arabicMessage(e.failure))
        }
        // v1: جوب in-process — الـUUID هنا معرّف صف في «ملفاتي» بس، مش WorkManager id.
        registry.record(UUID.randomUUID(), realMedia.title, DownloadKind.CLIP)
        return workDir.absolutePath
    }

    override suspend fun previewStream(
        media: ToolMediaSummary,
        quality: ToolQualityChoice?,
    ): DownloaderToolGateway.PreviewStream {
        val realMedia = resolvedMedia[media.sourceUrl]
            ?: throw Exception("حلّل الرابط من جديد عشان نكمل.")
        val option = quality?.let { resolvedOptions[it.id] } ?: bestVideoOption(realMedia)
        // ملحوظة: RemoteUrl.from بترجع النوع العام FrameSource، فالبناء المباشر أوضح هنا.
        val source = FrameSource.RemoteUrl(
            url = realMedia.sourceUrl,
            infoJsonPath = realMedia.infoJsonPath,
            formatSelector = option.formatSelector,
        )
        val urls = try {
            clipEngine.resolveStreamUrls(source)
        } catch (e: YtDlpException) {
            throw Exception(arabicMessage(e.failure))
        }
        return DownloaderToolGateway.PreviewStream(urls = urls, userAgent = source.userAgent)
    }

    /**
     * NourTube 6.1: تنزيل جزء واحد من الفيديو بنفس طريقة اللقطات (yt-dlp --download-sections)
     * ويرجع ملفه المحلي. الاستخراج من ملف محلي هو الطريق الموثوق: رابط الموقع المباشر كان
     * بيرفض أو يقطع مع FFmpeg (بلاغ إسلام 2026-12-30: «صورة» و«فريمات» بيقعوا برسالة
     * «حصلت مشكلة غير متوقعة» بينما اللقطات بتشتغل).
     */
    private suspend fun downloadSectionFile(
        realMedia: AnalyzedMedia,
        option: QualityOption,
        range: ClipRange,
    ): File {
        val request = ClipDownloadRequest.from(
            media = realMedia,
            option = option,
            ranges = listOf(range),
            mode = ClipOutputMode.SEPARATE,
        )
        val workDir = File(toolDir(), "jimmi-sections/${System.currentTimeMillis()}")
        val result = try {
            clipEngine.downloadClips(request, workDir, "section-${UUID.randomUUID()}")
        } catch (e: YtDlpException) {
            throw Exception(arabicMessage(e.failure))
        }
        return result.clips.firstOrNull()?.file
            ?: throw Exception("تنزيل الجزء فشل — جرّب تاني.")
    }

    /** حذف مجلد الجزء المؤقت اللي اتنزّل للاستخراج (الملف جواه clip-000/). */
    private fun deleteSectionOf(sectionFile: File) {
        runCatching { sectionFile.parentFile?.parentFile?.deleteRecursively() }
    }

    /** كاش مصغرات التايم لاين: آخر مدى اتولد لكل رابط، عشان السحب رايح جاي ميعيدش التوليد. */
    private val thumbsCache = mutableMapOf<String, List<DownloaderToolGateway.TimelineThumb>>()

    override suspend fun timelineThumbnails(
        media: ToolMediaSummary,
        startMs: Long,
        endMs: Long,
        maxCount: Int,
    ): List<DownloaderToolGateway.TimelineThumb> {
        val realMedia = resolvedMedia[media.sourceUrl] ?: return emptyList()
        if (endMs <= startMs || maxCount < 1) return emptyList()
        val cacheKey = "${media.sourceUrl}|$startMs|$endMs|$maxCount"
        thumbsCache[cacheKey]?.let { return it }
        val option = bestVideoOption(realMedia)
        val intervalMs = maxOf(40L, (endMs - startMs) / maxCount)
        val outDir = File(toolDir(), "jimmi-thumbs/${System.currentTimeMillis()}")
        val frames = try {
            if (endMs - startMs <= SECTION_THUMBS_MAX_MS) {
                // نفس طريق 6.1 الموثوق: الجزء يتنزل محليًا الأول وبعدين الفريمات من الملف.
                val section = downloadSectionFile(realMedia, option, ClipRange(startMs, endMs))
                try {
                    clipEngine.extractFramesEvery(
                        source = FrameSource.LocalFile(section),
                        intervalMs = intervalMs,
                        outputDir = outDir,
                        maxFrames = maxCount + 2,
                        durationMs = endMs - startMs,
                        scaleWidth = 320,
                    ).map { it.copy(atMs = startMs + (it.atMs ?: 0L)) }
                } finally {
                    deleteSectionOf(section)
                }
            } else {
                // مدى واسع (زوم بره): قراءة مباشرة من الرابط بسييك — الفريمات رخيصة والباندويدث
                // على قد المدى بس، والفشل هنا بيرجع فاضي من غير ما يوقع حاجة.
                clipEngine.extractFramesEvery(
                    source = FrameSource.RemoteUrl.from(realMedia, option),
                    intervalMs = intervalMs,
                    outputDir = outDir,
                    maxFrames = maxCount + 2,
                    startMs = startMs,
                    endMs = endMs,
                    durationMs = media.durationMs,
                    scaleWidth = 320,
                )
            }
        } catch (e: Exception) {
            return emptyList()
        }
        val thumbs = frames
            .filter { it.file.isFile && it.file.length() > 0L }
            .mapNotNull { frame ->
                frame.atMs?.let { at ->
                    DownloaderToolGateway.TimelineThumb(atMs = at, path = frame.file.absolutePath)
                }
            }
            .sortedBy { it.atMs }
        if (thumbs.isNotEmpty()) {
            thumbsCache.clear()
            thumbsCache[cacheKey] = thumbs
            pruneThumbsDirs(keep = outDir)
        }
        return thumbs
    }

    /** يسيب أحدث 3 مجلدات مصغرات ويمسح الباقي عشان المساحة متتمليش. */
    private fun pruneThumbsDirs(keep: File) {
        runCatching {
            val dirs = File(toolDir(), "jimmi-thumbs").listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            dirs.drop(3).forEach { if (it != keep) it.deleteRecursively() }
        }
    }

    override suspend fun extractFrameAt(media: ToolMediaSummary, atMs: Long): String {
        val realMedia = resolvedMedia[media.sourceUrl]
            ?: throw Exception("حلّل الرابط من جديد عشان نكمل.")
        val option = bestVideoOption(realMedia)
        val outFile = File(toolDir(), "jimmi-frames/frame-${System.currentTimeMillis()}.jpg")
        // الأساسي (6.1): ثوانٍ حوالين اللحظة تتنزّل محليًا وبعدين الاستخراج من الملف.
        val sectionStart = maxOf(0L, atMs - 1_500L)
        val sectionEnd = maxOf(
            sectionStart + 500L,
            media.durationMs?.let { minOf(it, atMs + 1_500L) } ?: (atMs + 1_500L),
        )
        var sectionError: Exception? = null
        try {
            val section = downloadSectionFile(realMedia, option, ClipRange(sectionStart, sectionEnd))
            try {
                clipEngine.extractFrameAt(
                    FrameSource.LocalFile(section),
                    atMs - sectionStart,
                    outFile,
                )
            } catch (e: YtDlpException) {
                throw Exception(arabicMessage(e.failure))
            } finally {
                deleteSectionOf(section)
            }
        } catch (e: Exception) {
            sectionError = e
        }
        if (!outFile.isFile || outFile.length() == 0L) {
            // خطة بديلة: الطريقة القديمة على الرابط المباشر.
            try {
                clipEngine.extractFrameAt(
                    FrameSource.RemoteUrl.from(realMedia, option),
                    atMs,
                    outFile,
                )
            } catch (e: YtDlpException) {
                throw sectionError ?: Exception(arabicMessage(e.failure))
            }
        }
        registry.record(UUID.randomUUID(), realMedia.title, DownloadKind.IMAGE)
        return outFile.absolutePath
    }

    override suspend fun extractFramesEvery(
        media: ToolMediaSummary,
        intervalMs: Long,
        maxFrames: Int,
        startMs: Long,
        endMs: Long?,
    ): String {
        val realMedia = resolvedMedia[media.sourceUrl]
            ?: throw Exception("حلّل الرابط من جديد عشان نكمل.")
        val option = bestVideoOption(realMedia)
        val outDir = File(toolDir(), "jimmi-frames/${System.currentTimeMillis()}")
        // الأساسي (6.1): الجزء المطلوب يتنزّل محليًا الأول وبعدين الفريمات تتاخد من الملف —
        // قراءة الفيديو كله من الرابط المباشر كانت بتقع خصوصًا في الفيديوهات الطويلة.
        val rangeEnd = endMs ?: media.durationMs
        var extracted = false
        if (rangeEnd != null && rangeEnd > startMs) {
            try {
                val section = downloadSectionFile(realMedia, option, ClipRange(startMs, rangeEnd))
                try {
                    clipEngine.extractFramesEvery(
                        source = FrameSource.LocalFile(section),
                        intervalMs = intervalMs,
                        outputDir = outDir,
                        maxFrames = maxFrames,
                        durationMs = rangeEnd - startMs,
                    )
                } catch (e: YtDlpException) {
                    throw Exception(arabicMessage(e.failure))
                } finally {
                    deleteSectionOf(section)
                }
                extracted = true
            } catch (e: Exception) {
                // بيكمّل على الخطة البديلة تحت.
            }
        }
        if (!extracted) {
            try {
                clipEngine.extractFramesEvery(
                    source = FrameSource.RemoteUrl.from(realMedia, option),
                    intervalMs = intervalMs,
                    outputDir = outDir,
                    maxFrames = maxFrames,
                    startMs = startMs,
                    endMs = endMs,
                    durationMs = media.durationMs,
                )
            } catch (e: YtDlpException) {
                throw Exception(arabicMessage(e.failure))
            }
        }
        registry.record(UUID.randomUUID(), realMedia.title, DownloadKind.FRAMES)
        return outDir.absolutePath
    }

    // NourTube 6: عرض النتائج المستخرجة جوه الأداة نفسها (بلاغ إسلام 2026-12-29: «الفريمات
    // والصور مش بتظهر هنا»). الاستخراج كان بيكتب ملفات تحت jimmi-frames ويسجل صفوفًا في
    // «ملفاتي» من غير أي معاينة بصرية في أي شاشة.
    override suspend fun extractedImages(): List<String> = withContext(Dispatchers.IO) {
        val root = File(toolDir(), "jimmi-frames")
        if (!root.exists()) return@withContext emptyList()
        root.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
            .sortedByDescending { it.lastModified() }
            .take(MAX_EXTRACTED_IMAGES)
            .map { it.absolutePath }
            .toList()
    }

    override suspend fun imagesUnder(path: String): List<String> = withContext(Dispatchers.IO) {
        val file = File(path)
        when {
            file.isFile -> listOf(file.absolutePath)
            file.isDirectory -> file.walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
                .sortedBy { it.name }
                .map { it.absolutePath }
                .toList()
            else -> emptyList()
        }
    }

    private fun resolve(media: ToolMediaSummary, quality: ToolQualityChoice): Pair<AnalyzedMedia, QualityOption> {
        val realMedia = resolvedMedia[media.sourceUrl]
            ?: throw Exception("حلّل الرابط من جديد عشان نكمل.")
        val option = resolvedOptions[quality.id]
            ?: throw Exception("الجودة دي مش متاحة بعد إعادة التحليل — اختار من جديد.")
        return realMedia to option
    }

    /** أفضل خيار فيه صورة: أعلى ارتفاع معروف، وإلا أول خيار فيديو، وإلا أول خيار عمومًا. */
    private fun bestVideoOption(media: AnalyzedMedia): QualityOption =
        media.options.filter { it.kind == QualityOption.Kind.VIDEO }
            .maxByOrNull { it.height ?: 0 }
            ?: media.options.firstOrNull()
            ?: throw Exception("مفيش صيغ متاحة للرابط ده.")

    /** مجلد مخرجات الأداة: التخزين الخارجي الخاص بالتطبيق، والداخلي لو الخارجي مش متاح. */
    private fun toolDir(): File = context.getExternalFilesDir(null) ?: context.filesDir

    private fun optionDetail(option: QualityOption): String? {
        val size = option.estimatedBytes?.let { bytes ->
            if (bytes >= 1024 * 1024) "%.1f MB".format(bytes / (1024.0 * 1024.0)) else "${bytes / 1024} KB"
        }
        return listOfNotNull(option.extension.uppercase(), size).joinToString(" • ").ifEmpty { null }
    }

    /** رسالة عربية بسيطة لكل فشل معروف من المحرك — الشاشة بتعرضها زي ما هي. */
    private fun arabicMessage(failure: YtDlpFailure): String = when (failure) {
        YtDlpFailure.PRIVATE -> "المحتوى ده خاص ومحتاج تسجيل دخول."
        YtDlpFailure.LOGIN_REQUIRED -> "الموقع طالب تسجيل دخول عشان يكمّل."
        YtDlpFailure.AGE_RESTRICTED -> "المحتوى ده مقيد بالعمر."
        YtDlpFailure.GEO_BLOCKED -> "المحتوى ده محجوب في منطقتك."
        YtDlpFailure.DRM -> "المحتوى ده محمي (DRM) ومش بيتنزّل."
        YtDlpFailure.NOT_FOUND -> "الرابط مش موجود أو اتحذف."
        YtDlpFailure.FORBIDDEN -> "الموقع رفض الطلب — جرّب تاني أو بدّل الشبكة."
        YtDlpFailure.TOO_MANY_REQUESTS -> "طلبات كتير في وقت قصير — استنى شوية وجرّب تاني."
        YtDlpFailure.UNSUPPORTED_URL -> "الرابط ده مش مدعوم."
        YtDlpFailure.NO_VIDEO -> "ملقيناش فيديو في الرابط ده."
        YtDlpFailure.LIVE_NOT_STARTED -> "البث ده لسه مبدأش."
        YtDlpFailure.FORMAT_UNAVAILABLE -> "الجودة دي مش متاحة دلوقتي."
        YtDlpFailure.BOT_CHECK -> "الموقع طالب تحقق من الـVPN/البوت — بدّل الشبكة وجرّب تاني."
        YtDlpFailure.NO_SPACE -> "مفيش مساحة فاضية كفاية على الموبايل."
        YtDlpFailure.NETWORK -> "مشكلة في الشبكة — اتأكد من الاتصال وجرّب تاني."
        YtDlpFailure.TIMEOUT -> "الطلب خد وقت أطول من اللازم — جرّب تاني."
        YtDlpFailure.ENGINE_NOT_READY -> "محرك التنزيل لسه بيجهز — استنى ثواني وجرّب تاني."
        YtDlpFailure.UNKNOWN -> "حصلت مشكلة غير متوقعة — جرّب تاني."
    }
}

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
private const val MAX_EXTRACTED_IMAGES = 200

@Module
@InstallIn(SingletonComponent::class)
abstract class DownloaderToolModule {
    @Binds
    @Singleton
    abstract fun bindDownloaderToolGateway(impl: DownloaderToolGatewayImpl): DownloaderToolGateway
}
