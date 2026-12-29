package com.nourtube.app.ytdlp

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlin.concurrent.thread
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Progress of a running download: [percent] 0–100 (or < 0 when unknown), [etaSeconds] or < 0. */
data class YtDlpProgress(val percent: Float, val etaSeconds: Long)

/**
 * NourTube's yt-dlp engine. It works with any public, non-DRM link on the ~1,800 sites yt-dlp supports.
 *
 * Every call runs on [Dispatchers.IO]. The first call unpacks Python + FFmpeg from the APK (a one-off
 * couple of seconds). [ensureReady] is idempotent and safe to call from several jobs at once.
 */
interface YtDlpEngine {
    /** True while yt-dlp updates itself (first use each day, or after a 403). Up to a minute on slow links. */
    val updating: StateFlow<Boolean>

    suspend fun ensureReady()

    /** Reads a link without downloading. Throws [YtDlpException]. */
    suspend fun analyze(url: String, userAgent: String? = null): AnalyzedMedia

    /**
     * Downloads into [workDir] (created if needed) and returns the finished file. [processId] lets
     * [cancel] stop it. Partial `.part` files stay in [workDir], so the same [workDir] resumes later.
     * Throws [YtDlpException].
     */
    suspend fun download(
        request: YtDlpDownloadRequest,
        workDir: File,
        processId: String,
        onProgress: (YtDlpProgress) -> Unit,
    ): File

    /** Stops a running [download]. Returns true when a process was found. */
    fun cancel(processId: String): Boolean

    /**
     * Reads a playlist or channel page without downloading: a flat listing of its entries, in page
     * order. [offset] skips that many entries (paging), [limit] caps how many come back (at most
     * [PLAYLIST_MAX_ENTRIES]). Returns null when the link is not a playlist at all.
     */
    suspend fun analyzePlaylist(url: String, offset: Int = 0, limit: Int = PLAYLIST_MAX_ENTRIES): PlaylistAnalysis?

    /**
     * Grabs one still frame of the video at [timestampSeconds] into [outDir] and returns the JPEG.
     * Uses FFmpeg input seeking on the best direct stream URL, so the whole video is NOT downloaded.
     */
    suspend fun grabFrame(url: String, timestampSeconds: Double, outDir: File): File

    /**
     * Extracts still frames every [everySeconds] seconds into [outDir] (named `frame_0001.jpg`…),
     * at most [maxFrames] of them, and returns the files in order. FFmpeg reads the stream through,
     * so this costs about as much traffic as watching the video once.
     */
    suspend fun extractFrames(url: String, everySeconds: Double, outDir: File, maxFrames: Int = 300): List<File>

    /**
     * Media found on a generic web page. yt-dlp's generic extraction is tried first (its result, if
     * any, comes first in the list, marked `viaExtractor`); the page HTML is then parsed for
     * `<img>`/`<video>`/`<source>` in document order. Throws [YtDlpException] when nothing is found.
     */
    suspend fun analyzeWebPage(url: String): List<WebMediaItem>

    /** Updates yt-dlp itself (sites change, and the fix is usually a newer yt-dlp). Returns the new version, or null when it was already current. */
    suspend fun update(): String?

    suspend fun version(): String?
}

@Singleton
class YoutubeDlAndroidEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) : YtDlpEngine {

    private val initLock = Mutex()
    private val freshnessLock = Mutex()
    private val _updating = MutableStateFlow(false)
    override val updating: StateFlow<Boolean> = _updating.asStateFlow()
    @Volatile private var ready = false
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    /**
     * The yt-dlp bundled in the library is months old by the time it ships, and YouTube answers old
     * versions with HTTP 403 on the actual media download (seen on device: bundled 2025.11.12, 403 on
     * every YouTube download, though analyzing still worked). So before real work the engine updates
     * itself, at most once per [UPDATE_INTERVAL_MS]. A failed update (offline) is ignored, and the
     * current version is used.
     */
    private suspend fun ensureFresh(force: Boolean = false) {
        freshnessLock.withLock {
            val last = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
            if (!force && !updateDue(last, System.currentTimeMillis())) return
            _updating.value = true
            try {
                withContext(Dispatchers.IO) {
                    runCatching { YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE) }
                }
            } finally {
                _updating.value = false
            }
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, System.currentTimeMillis()).apply()
        }
    }

    override suspend fun ensureReady() {
        if (ready) return
        initLock.withLock {
            if (ready) return
            withContext(Dispatchers.IO) {
                try {
                    YoutubeDL.getInstance().init(context)
                    FFmpeg.getInstance().init(context)
                } catch (e: Throwable) {
                    throw YtDlpException(YtDlpFailure.ENGINE_NOT_READY, e.message, e)
                }
            }
            ready = true
        }
    }

    override suspend fun analyze(url: String, userAgent: String?): AnalyzedMedia {
        ensureReady()
        ensureFresh()
        return withContext(Dispatchers.IO) {
            val request = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
                userAgent?.let { addOption("--user-agent", it) }
            }
            val output = runCatchingYtDlp { YoutubeDL.getInstance().execute(request).out }
            val infoFile = File(infoDir(), "${url.hashCode().toUInt()}-${System.currentTimeMillis()}.info.json")
            runCatching { infoFile.writeText(output) }
            pruneOldInfoFiles()
            parseAnalyzedMedia(output, url, infoFile.takeIf { it.exists() }?.absolutePath)
        }
    }

    override suspend fun download(
        request: YtDlpDownloadRequest,
        workDir: File,
        processId: String,
        onProgress: (YtDlpProgress) -> Unit,
    ): File {
        ensureReady()
        ensureFresh()
        return try {
            downloadOnce(request, workDir, processId, onProgress)
        } catch (e: YtDlpException) {
            // A 403 or "format not available" usually means the site changed. Force one update now
            // (not waiting for the daily check) and try once more. The .part file resumes.
            if (e.failure != YtDlpFailure.FORBIDDEN && e.failure != YtDlpFailure.FORMAT_UNAVAILABLE) throw e
            ensureFresh(force = true)
            // Re-extract with the new version. The cached info JSON holds the old version's media URLs.
            downloadOnce(request.copy(infoJsonPath = null), workDir, processId, onProgress)
        }
    }

    private suspend fun downloadOnce(
        request: YtDlpDownloadRequest,
        workDir: File,
        processId: String,
        onProgress: (YtDlpProgress) -> Unit,
    ): File {
        return withContext(Dispatchers.IO) {
            workDir.mkdirs()
            if (request.sections.isEmpty()) {
                runYtDlpDownload(request, workDir, processId, section = null, onProgress)
                return@withContext finishedFile(workDir)
                    ?: throw YtDlpException(YtDlpFailure.UNKNOWN, "yt-dlp finished but no output file was found")
            }
            require(request.sections.size == 1 || request.combineSections) {
                "Several sections need combineSections=true; download them one job each otherwise"
            }
            require(request.sections.all { it.endSeconds > it.startSeconds }) { "Section end must be after its start" }
            if (request.sections.size == 1) {
                runYtDlpDownload(request, workDir, processId, request.sections.single(), onProgress)
                return@withContext finishedFile(workDir)
                    ?: throw YtDlpException(YtDlpFailure.UNKNOWN, "yt-dlp finished but no output file was found")
            }
            // Several sections, one output file: fetch each range on its own (yt-dlp names them all
            // `media.*`, so each needs its own folder), then let FFmpeg join them.
            val parts = request.sections.mapIndexed { index, section ->
                val partDir = File(workDir, "section-$index").apply { mkdirs() }
                runYtDlpDownload(request, partDir, "$processId-s$index", section) { progress ->
                    val overall = (index + progress.percent.coerceIn(0f, 100f) / 100f) / request.sections.size * 100f
                    onProgress(YtDlpProgress(overall, progress.etaSeconds))
                }
                finishedFile(partDir)
                    ?: throw YtDlpException(YtDlpFailure.UNKNOWN, "yt-dlp finished a section but no output file was found")
            }
            val merged = mergeSections(parts, workDir, audioOnly = request.audioOnly)
            parts.forEach { it.parentFile?.deleteRecursively() }
            merged
        }
    }

    /** One yt-dlp download run into [dir] (the whole media, or one [section] of it). */
    private suspend fun runYtDlpDownload(
        request: YtDlpDownloadRequest,
        dir: File,
        processId: String,
        section: MediaSection?,
        onProgress: (YtDlpProgress) -> Unit,
    ) {
        val info = request.infoJsonPath?.let(::File)?.takeIf { it.isFile }
        val ytRequest = (if (info != null) YoutubeDLRequest(emptyList()) else YoutubeDLRequest(request.sourceUrl)).apply {
            if (info != null) addOption("--load-info-json", info.absolutePath)
            addOption("-f", request.formatSelector)
            addOption("-o", File(dir, "$OUTPUT_BASENAME.%(ext)s").absolutePath)
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--continue")
            // One progress update per line, so every update reaches the progress callback.
            addOption("--newline")
            addOption("--socket-timeout", "30")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--concurrent-fragments", "8")
            if (section != null) {
                addOption("--download-sections", "*${formatSectionTime(section.startSeconds)}-${formatSectionTime(section.endSeconds)}")
            }
            if (request.audioOnly) {
                addOption("-x")
                addOption("--audio-format", request.audioFormat ?: "mp3")
                addOption("--audio-quality", "0")
            } else {
                addOption("--merge-output-format", "mp4")
            }
            request.rateLimitBytesPerSecond?.takeIf { it > 0 }?.let { addOption("-r", it.toString()) }
            request.userAgent?.let { addOption("--user-agent", it) }
        }
        runKillable(processId) {
            runCatchingYtDlp {
                YoutubeDL.getInstance().execute(ytRequest, processId) { percent, eta, line ->
                    // The library only recognises "… ETA mm:ss" lines. HLS/fragment downloads often
                    // print "ETA Unknown", so read the percent from the line ourselves (seen on
                    // device: an IPTV movie at 280 MB still showed 0%).
                    val p = if (percent >= 0f) percent else percentFromLine(line) ?: -1f
                    onProgress(YtDlpProgress(p, eta))
                }
            }
        }
    }

    /** Joins section files into one `media.<ext>` in [workDir] with the bundled FFmpeg (concat demuxer). */
    private fun mergeSections(parts: List<File>, workDir: File, audioOnly: Boolean): File {
        val ext = parts.first().extension.ifBlank { if (audioOnly) "mp3" else "mp4" }
        val output = File(workDir, "$OUTPUT_BASENAME.$ext")
        val listFile = File(workDir, "sections.txt")
        listFile.writeText(parts.joinToString("\n") { "file '${it.absolutePath.replace("'", "'\\''")}'" })
        val copyArgs = listOf("-f", "concat", "-safe", "0", "-i", listFile.absolutePath, "-c", "copy", "-y", output.absolutePath)
        val copied = runCatching { runFfmpeg(copyArgs); output.exists() && output.length() > 0 }.getOrDefault(false)
        if (!copied) {
            // Same-source sections should stream-copy; if the muxer refuses, re-encode once.
            output.delete()
            val encodeArgs = if (audioOnly) {
                listOf("-f", "concat", "-safe", "0", "-i", listFile.absolutePath, "-c:a", "libmp3lame", "-q:a", "2", "-y", output.absolutePath)
            } else {
                listOf("-f", "concat", "-safe", "0", "-i", listFile.absolutePath, "-c:v", "libx264", "-c:a", "aac", "-y", output.absolutePath)
            }
            runFfmpeg(encodeArgs)
        }
        listFile.delete()
        if (!output.exists() || output.length() == 0L) {
            throw YtDlpException(YtDlpFailure.UNKNOWN, "FFmpeg could not merge the sections")
        }
        return output
    }

    /** Runs the bundled FFmpeg once; throws [YtDlpException] when it reports failure. */
    private fun runFfmpeg(args: List<String>) {
        val request = com.yausername.ffmpeg.FFmpegRequest().apply { addArguments(args) }
        val response = try {
            FFmpeg.getInstance().execute(request)
        } catch (e: Exception) {
            throw YtDlpException(YtDlpFailure.UNKNOWN, e.message, e)
        }
        if (!response.isSuccessful) {
            throw YtDlpException(YtDlpFailure.UNKNOWN, response.error ?: "FFmpeg failed")
        }
    }

    /**
     * Runs a blocking yt-dlp call on its own thread and kills the process if this coroutine is
     * cancelled (Pause, Cancel, Wi-Fi lost).
     *
     * `execute` blocks a thread until yt-dlp exits, and cancelling a coroutine does not interrupt
     * a blocking call. Seen on device: after Pause the `.part` file kept growing, and a Resume would
     * have started a second yt-dlp writing the same file.
     */
    private suspend fun <T> runKillable(processId: String, block: () -> T): T {
        val result = CompletableDeferred<T>()
        thread(name = "yt-dlp-$processId", isDaemon = true) {
            try {
                result.complete(block())
            } catch (e: Throwable) {
                result.completeExceptionally(e)
            }
        }
        try {
            return result.await()
        } catch (e: CancellationException) {
            cancel(processId)
            throw e
        }
    }

    override fun cancel(processId: String): Boolean =
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }.getOrDefault(false)

    override suspend fun update(): String? {
        ensureReady()
        return withContext(Dispatchers.IO) {
            val status = runCatchingYtDlp {
                YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
            }
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, System.currentTimeMillis()).apply()
            if (status == YoutubeDL.UpdateStatus.DONE) YoutubeDL.getInstance().version(context) else null
        }
    }

    override suspend fun version(): String? {
        ensureReady()
        return withContext(Dispatchers.IO) { runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() }
    }

    override suspend fun analyzePlaylist(url: String, offset: Int, limit: Int): PlaylistAnalysis? {
        ensureReady()
        ensureFresh()
        return withContext(Dispatchers.IO) {
            val start = offset.coerceAtLeast(0)
            val count = limit.coerceIn(1, PLAYLIST_MAX_ENTRIES)
            val request = YoutubeDLRequest(url).apply {
                addOption("--flat-playlist")
                addOption("--dump-single-json")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
                addOption("--playlist-start", (start + 1).toString())
                addOption("--playlist-end", (start + count).toString())
            }
            val output = runCatchingYtDlp { YoutubeDL.getInstance().execute(request).out }
            parsePlaylistAnalysis(output, url, count)
        }
    }

    override suspend fun grabFrame(url: String, timestampSeconds: Double, outDir: File): File {
        ensureReady()
        return withContext(Dispatchers.IO) {
            outDir.mkdirs()
            val streamUrl = directStreamUrl(url)
            val output = File(outDir, "frame-${(timestampSeconds * 1000).toLong()}.jpg")
            // -ss BEFORE -i: input seeking — FFmpeg jumps straight to the timestamp instead of
            // reading the whole stream, so a frame costs a few seconds of traffic, not the video.
            runFfmpeg(
                listOf(
                    "-ss", formatSectionTime(timestampSeconds),
                    "-i", streamUrl,
                    "-frames:v", "1",
                    "-q:v", "2",
                    "-y", output.absolutePath,
                ),
            )
            if (!output.exists() || output.length() == 0L) {
                throw YtDlpException(YtDlpFailure.UNKNOWN, "FFmpeg produced no frame")
            }
            output
        }
    }

    override suspend fun extractFrames(url: String, everySeconds: Double, outDir: File, maxFrames: Int): List<File> {
        ensureReady()
        require(everySeconds > 0) { "Frame interval must be positive" }
        return withContext(Dispatchers.IO) {
            outDir.mkdirs()
            val streamUrl = directStreamUrl(url)
            runFfmpeg(
                listOf(
                    "-i", streamUrl,
                    "-vf", "fps=1/${formatSectionTime(everySeconds)}",
                    "-frames:v", maxFrames.coerceIn(1, 1000).toString(),
                    "-q:v", "3",
                    "-y", File(outDir, "frame_%04d.jpg").absolutePath,
                ),
            )
            outDir.listFiles { f -> f.isFile && f.name.startsWith("frame_") && f.extension == "jpg" }
                ?.sortedBy { it.name }
                ?.takeIf { it.isNotEmpty() }
                ?: throw YtDlpException(YtDlpFailure.UNKNOWN, "FFmpeg produced no frames")
        }
    }

    override suspend fun analyzeWebPage(url: String): List<WebMediaItem> {
        ensureReady()
        ensureFresh()
        return withContext(Dispatchers.IO) {
            val items = mutableListOf<WebMediaItem>()
            // 1) yt-dlp's generic extractor first: when the page carries a real video, this is the
            //    only reliable way to reach it (the HTML often holds just a player shell).
            val extracted = runCatching { analyze(url) }.getOrNull()
            if (extracted != null) {
                items += WebMediaItem(
                    url = extracted.sourceUrl,
                    name = extracted.title,
                    kind = WebMediaItem.Kind.VIDEO,
                    viaExtractor = true,
                )
            }
            // 2) The page itself: every <img>/<video>/<source> in document order.
            val html = fetchPageHtml(url)
            if (html != null) {
                parseWebMediaItems(html, url)
                    .filter { candidate -> items.none { it.url == candidate.url } }
                    .forEach { items += it }
            }
            if (items.isEmpty()) throw YtDlpException(YtDlpFailure.NO_VIDEO, "No media found on this page")
            items
        }
    }

    /** The best direct stream URL for [url] (`yt-dlp -g`), video first — what FFmpeg can open as-is. */
    private fun directStreamUrl(url: String): String {
        for (selector in listOf("bv*/b", "b/bv*")) {
            val request = YoutubeDLRequest(url).apply {
                addOption("-g")
                addOption("-f", selector)
                addOption("--no-playlist")
                addOption("--socket-timeout", "15")
            }
            val out = runCatchingYtDlp { YoutubeDL.getInstance().execute(request).out }
            val first = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("http") }
            if (first != null) return first
        }
        throw YtDlpException(YtDlpFailure.NO_VIDEO, "No direct stream URL for this link")
    }

    /** Fetches a page's HTML for media parsing. Null on any failure (the caller may still succeed). */
    private fun fetchPageHtml(url: String): String? = runCatching {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        if (connection.responseCode !in 200..299) return@runCatching null
        connection.inputStream.bufferedReader().use { reader ->
            val builder = StringBuilder()
            val buffer = CharArray(8192)
            var total = 0
            while (true) {
                val read = reader.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_HTML_CHARS) break
                builder.append(buffer, 0, read)
            }
            builder.toString()
        }
    }.getOrNull()

    private fun infoDir(): File = File(context.cacheDir, "ytdlp-info").apply { mkdirs() }

    /** Info JSONs are only useful for the next few hours (stream URLs expire). Keep the directory small. */
    private fun pruneOldInfoFiles() {
        val cutoff = System.currentTimeMillis() - INFO_JSON_MAX_AGE_MS
        infoDir().listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private companion object {
        const val PREFS = "nourtube_ytdlp_engine"
        const val KEY_LAST_UPDATE_CHECK = "lastUpdateCheck"
        const val OUTPUT_BASENAME = "media"
        const val INFO_JSON_MAX_AGE_MS = 6 * 60 * 60 * 1000L
    }
}

private val DOWNLOAD_PERCENT = Regex("""^\[download\]\s+(\d{1,3}(?:\.\d+)?)%""")

/** "[download]  20.3% of ~ 1.2GiB at 7MiB/s ETA Unknown (frag 203/1000)" -> 20.3. Other lines -> null. */
internal fun percentFromLine(line: String?): Float? =
    line?.let { DOWNLOAD_PERCENT.find(it.trim())?.groupValues?.get(1)?.toFloatOrNull() }?.takeIf { it in 0f..100f }

/** How often the engine checks for a newer yt-dlp. */
internal const val UPDATE_INTERVAL_MS = 24 * 60 * 60 * 1000L

/** True when the last check is older than [UPDATE_INTERVAL_MS], never happened, or the clock went backwards. */
internal fun updateDue(lastCheckMs: Long, nowMs: Long): Boolean =
    lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= UPDATE_INTERVAL_MS

/** The merged / converted result: the newest `media.*` that is not a partial or an intermediate stream. */
internal fun finishedFile(workDir: File): File? =
    workDir.listFiles()
        ?.filter { it.isFile && isFinishedOutputName(it.name) }
        ?.maxByOrNull { it.lastModified() }

/** `media.mp4` / `media.mp3` yes; `media.mp4.part`, `media.f137.mp4`, `media.temp.mp4`, `*.ytdl` no. */
internal fun isFinishedOutputName(name: String): Boolean {
    if (!name.startsWith("media.")) return false
    val rest = name.removePrefix("media.")
    return rest.isNotEmpty() && '.' !in rest && rest != "part" && rest != "ytdl"
}

/** Wraps a library call so every failure leaves as a classified [YtDlpException]. */
private inline fun <T> runCatchingYtDlp(block: () -> T): T = try {
    block()
} catch (e: YtDlpException) {
    throw e
} catch (e: YoutubeDL.CanceledException) {
    throw e
} catch (e: Exception) {
    val text = e.message
    throw YtDlpException(classifyYtDlpError(text), text, e)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class YtDlpEngineModule {
    @Binds
    @Singleton
    abstract fun bindEngine(impl: YoutubeDlAndroidEngine): YtDlpEngine
}
