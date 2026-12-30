package com.nourtube.app.feature.downloads.ytdlp.tool

/**
 * بوابة الربط الوحيدة بين شاشة الأداة وباقي التطبيق.
 *
 * لماذا واجهة؟ لأنني لم أقرأ توقيعات NourTube4 الفعلية (الريبو غير ظاهر لي)،
 * فالشاشة والـViewModel مبنيان على هذه الواجهة فقط، والمدير يكتب التنفيذ
 * (Adapter) مرة واحدة وقت الدمج على العقود المعلنة في الجروب:
 *
 * - analyze(): على تحليل الروابط الحالي (LinkAnalyzer / AnalyzeLinkViewModel)،
 *   وتسجيل الرابط في سجل رقم 9 يحصل هناك كما هو.
 * - enqueueFullVideo()/enqueueAudio(): على LinkDownloadQueue.enqueue الحالي،
 *   بتحويل ToolQualityChoice.id إلى QualityOption الفعلي المحفوظ عند المدير.
 * - downloadClips(): ClipDownloadRequest.from(media, option, ranges) ثم
 *   ClipEngine.downloadClips(request, workDir, processId) بتاعة رقم 3،
 *   والتسجيل في مدير التنزيلات بـ kind=CLIP (عقد رقم 9).
 * - extractFrameAt(): ClipEngine.extractFrameAt(source, atMs, outputFile)،
 *   والتسجيل بـ kind=IMAGE.
 * - extractFramesEvery(): ClipEngine.extractFramesEvery(source, intervalMs,
 *   outputDir, maxFrames, startMs, endMs)، والتسجيل بـ kind=FRAMES.
 *
 * كل دالة ترمي Exception برسالة عربية جاهزة للعرض عند الفشل (أو يحوّل المدير
 * YtDlpException عبر messageRes() الحالية قبل الرمي).
 */
interface DownloaderToolGateway {

    data class Analysis(
        val media: ToolMediaSummary,
        val qualities: List<ToolQualityChoice>,
    )

    suspend fun analyze(url: String): Analysis

    /**
     * NourTube 6.1: روابط بث مباشرة قابلة للتشغيل لمحرر التايم لاين — الرابط الأول فيديو،
     * والتاني (لو موجود) صوت منفصل بيتركّب عليه. [userAgent] يتبعت مع طلبات التشغيل.
     */
    data class PreviewStream(val urls: List<String>, val userAgent: String?)

    suspend fun previewStream(media: ToolMediaSummary, quality: ToolQualityChoice?): PreviewStream

    /** NourTube 6.2: مصغرة واحدة من شريط فريمات التايم لاين — وقتها وملف صورتها. */
    data class TimelineThumb(val atMs: Long, val path: String)

    /**
     * NourTube 6.2: فريمات مصغرة (عرض 320) للمدى [startMs]..[endMs] بحد أقصى [maxCount]،
     * عشان التايم لاين يعرض كل فريم وصورة زي برامج المونتاج. الفشل بيرجع قايمة فاضية
     * (الشريط بيختفي بهدوء) ومش بيوقع الأداة.
     */
    suspend fun timelineThumbnails(
        media: ToolMediaSummary,
        startMs: Long,
        endMs: Long,
        maxCount: Int,
    ): List<TimelineThumb>

    /** تنزيل الفيديو كاملًا بالجودة المختارة. يرجع معرّف الجوب في «ملفاتي». */
    suspend fun enqueueFullVideo(media: ToolMediaSummary, quality: ToolQualityChoice): String

    /** تنزيل الصوت فقط بالجودة المختارة. يرجع معرّف الجوب في «ملفاتي». */
    suspend fun enqueueAudio(media: ToolMediaSummary, quality: ToolQualityChoice): String

    /**
     * تنزيل اللقطات من غير تنزيل الفيديو كله (download-sections عند رقم 3).
     * [quality] قد تكون null لو المحرك يختار الأفضل تلقائيًا.
     */
    suspend fun downloadClips(
        media: ToolMediaSummary,
        quality: ToolQualityChoice?,
        ranges: List<ClipRangeMs>,
        mode: ClipOutputModeUi,
    ): String

    /** صورة واحدة من الفيديو عند لحظة [atMs]. */
    suspend fun extractFrameAt(media: ToolMediaSummary, atMs: Long): String

    /**
     * فريمات كل [intervalMs] بحد أقصى [maxFrames] (افتراضي رقم 3: 500).
     * [startMs]/[endMs] بيحددوا الجزء (من تحديد التايم لاين)؛ الافتراضي الفيديو كله.
     */
    suspend fun extractFramesEvery(
        media: ToolMediaSummary,
        intervalMs: Long,
        maxFrames: Int,
        startMs: Long = 0L,
        endMs: Long? = null,
    ): String

    /**
     * NourTube 6: كل الصور/الفريمات المستخرجة المحفوظة عند الأداة، الأحدث أولًا (مسارات مطلقة).
     * الشاشة بتعرضها كشبكة معاينة — قبل كده الاستخراج كان بيتحفظ ملفات من غير ما يتعرض في أي حتة.
     */
    suspend fun extractedImages(): List<String>

    /** NourTube 6: صور ناتج واحد — ملف واحد بيرجع نفسه، ومجلد بيرجع كل الصور اللي فيه مرتبة بالاسم. */
    suspend fun imagesUnder(path: String): List<String>
}
