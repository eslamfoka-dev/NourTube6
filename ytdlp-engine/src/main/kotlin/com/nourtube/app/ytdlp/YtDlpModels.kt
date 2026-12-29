package com.nourtube.app.ytdlp

/** What the engine learned about a link: enough to show a "pick a quality" sheet. */
data class AnalyzedMedia(
    val sourceUrl: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long?,
    val uploader: String?,
    /** yt-dlp's extractor name ("Youtube", "Instagram", "generic"…), shown as the site label. */
    val site: String?,
    val options: List<QualityOption>,
    /**
     * Path of the cached `--dump-single-json` output. Handing it back via `--load-info-json` lets the
     * download skip a second extraction, so it starts faster and runs into fewer rate limits. It may be gone
     * by download time (the cache was cleared). The downloader then falls back to [sourceUrl].
     */
    val infoJsonPath: String?,
)

/** One choice in the quality sheet. [formatSelector] is passed to yt-dlp's `-f`. */
data class QualityOption(
    val kind: Kind,
    /** Display label without units, e.g. "1080p" / "720p60" / "MP3". */
    val label: String,
    val formatSelector: String,
    /** Final container extension ("mp4" / "mp3" / "m4a"…). */
    val extension: String,
    /** Best known size in bytes (video + audio when merged), or null when the site doesn't say. */
    val estimatedBytes: Long?,
    val height: Int? = null,
) {
    enum class Kind { VIDEO, AUDIO }
}

/** Why yt-dlp could not analyze or download a link. Classified from its error text. */
enum class YtDlpFailure {
    PRIVATE,
    LOGIN_REQUIRED,
    AGE_RESTRICTED,
    GEO_BLOCKED,
    DRM,
    NOT_FOUND,
    FORBIDDEN,
    TOO_MANY_REQUESTS,
    UNSUPPORTED_URL,
    NO_VIDEO,
    LIVE_NOT_STARTED,
    FORMAT_UNAVAILABLE,
    BOT_CHECK,
    NO_SPACE,
    NETWORK,
    TIMEOUT,
    ENGINE_NOT_READY,
    UNKNOWN,
}

/** Typed failure carried out of the engine. [detail] is yt-dlp's own text, kept for "Copy error". */
class YtDlpException(val failure: YtDlpFailure, val detail: String?, cause: Throwable? = null) :
    Exception(detail ?: failure.name, cause)

/** One download job, built from an [AnalyzedMedia] + the chosen [QualityOption]. */
data class YtDlpDownloadRequest(
    val sourceUrl: String,
    val infoJsonPath: String?,
    val formatSelector: String,
    val audioOnly: Boolean,
    /** `-r` value in bytes/second; null = unlimited. */
    val rateLimitBytesPerSecond: Long? = null,
    /** Sent as `--user-agent`. IPTV portals only serve their own players' agent (IPTVSmartersPro). */
    val userAgent: String? = null,
    /**
     * Time ranges to download instead of the whole video (yt-dlp `--download-sections`), so a clip
     * is fetched without downloading the full file. Empty = the whole media. When more than one
     * range is given, [combineSections] must be true: the engine downloads each range on its own
     * and merges them into one file with FFmpeg.
     */
    val sections: List<MediaSection> = emptyList(),
    /** Merge several [sections] into a single output file instead of failing. See [sections]. */
    val combineSections: Boolean = false,
    /** `--audio-format` for audio-only downloads ("mp3", "wav", "m4a"…). Null = mp3. */
    val audioFormat: String? = null,
)

/** One time range of a video, in seconds (fractions allowed). [endSeconds] must be after [startSeconds]. */
data class MediaSection(val startSeconds: Double, val endSeconds: Double)

/** One entry of a playlist or channel listing (flat analysis: no formats, just identity). */
data class PlaylistEntry(
    val id: String,
    val title: String,
    /** The entry's own page URL — what a later analyze/download call should open. */
    val url: String,
    val durationSeconds: Long?,
    val thumbnailUrl: String?,
)

/** A playlist/channel page read with `--flat-playlist`: identity plus its entries, in page order. */
data class PlaylistAnalysis(
    val sourceUrl: String,
    val title: String?,
    val uploader: String?,
    val site: String?,
    val entries: List<PlaylistEntry>,
    /** yt-dlp's `playlist_count` when it reports one (may exceed [entries] when capped). */
    val totalCount: Int?,
)

/** One image/video/audio found on a generic web page, in document order. */
data class WebMediaItem(
    val url: String,
    /** Display name: the page's own label (alt/title) or the file name from the URL. */
    val name: String,
    val kind: Kind,
    /**
     * True when this item is the page's main video as yt-dlp's generic extractor sees it: it must be
     * downloaded through yt-dlp using the page URL, not fetched as a plain file.
     */
    val viaExtractor: Boolean = false,
) {
    enum class Kind { IMAGE, VIDEO, AUDIO }
}
