package com.hizvoice.grab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class TaskState { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELLED }
enum class TaskKind { HTTP, TORRENT, MAGNET }

/**
 * V1.5 ranged-download hygiene. Every HTTP Range request is
 * capped at 4 MiB: googlevideo throttles/refuses long or
 * no-range reads (proven 2026-12-25: no-range GET 86 s vs
 * 3.3 s ranged on the same stream), and yt-dlp likewise
 * downloads in bounded chunks. A finished chunk inside a
 * segment just loops to the next chunk — it is not a retry
 * and not a dropped connection.
 */
object DownloadChunks {
    const val MAX_BYTES: Long = 4L * 1024 * 1024

    /** Inclusive Range end for a chunk starting at [pos],
     *  never past the segment's exclusive end. */
    fun endInclusive(pos: Long, segEndExclusive: Long): Long =
        minOf(segEndExclusive - 1, pos + MAX_BYTES - 1)

    /** Refusals a fresh extraction can heal (expired/capped
     *  signed URL): 401/403/410. */
    fun isRefusal(code: Int): Boolean = code in setOf(401, 403, 410)
}

class GrabTask(
    val id: String,
    val kind: TaskKind,
    var url: String,               // http url / magnet uri / torrent staging path
    var title: String,
    var fileName: String
) {
    @Volatile var state: TaskState = TaskState.QUEUED
    @Volatile var downloaded: Long = 0
    @Volatile var total: Long = 0
    @Volatile var speedBps: Long = 0
    @Volatile var status: String = "Queued"
    @Volatile var error: String? = null
    @Volatile var resultUri: String? = null
    @Volatile var resultPath: String? = null
    @Volatile var sha256: String? = null
    val paused = AtomicBoolean(false)
    val cancelled = AtomicBoolean(false)
    // V1.6: paused by the daily data limit (not by hand), so the
    // status can say why and Resume knows it overrides today.
    @Volatile var dailyPaused: Boolean = false
    // segment progress for HTTP resume (byte offsets reached per segment)
    @Volatile var segments: LongArray = LongArray(0)
    @Volatile var segmentCount: Int = 0
    // V1.2: page identity (UA/Referer/cookies/Accept) captured at
    // extraction; replayed on probe, every segment, resume, retry.
    // Persisted with the task so pause/app-restart keep it.
    @Volatile var headers: StreamHeaders? = null
    @Volatile var sourceUrl: String? = null   // page link, for stream refresh
    @Volatile var optionLabel: String? = null
    @Volatile var audioOnly: Boolean = false
    // V1.4 adaptive YouTube companion audio: downloaded as a second
    // part, then muxed with the video part into one MP4. Persisted
    // so pause/restart/resume keep the pair and merge stage.
    @Volatile var companionUrl: String? = null
    @Volatile var companionTotal: Long = 0
    @Volatile var companionDownloaded: Long = 0
    @Volatile var companionSegments: LongArray = LongArray(0)
    @Volatile var companionSegmentCount: Int = 0
    @Volatile var videoTotal: Long = 0  // adaptive: video part size (t.total = combined)
    val createdAt: Long = System.currentTimeMillis()
    val progress: Float get() = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
}

object GrabEngine {
    val tasks = mutableListOf<GrabTask>()
    @Volatile var listener: (() -> Unit)? = null
    @Volatile var wifiOnly: Boolean = false
    // V1.6 speed + daily data limits. One shared limiter/counter
    // for every surface: HTTP segments (primary + companion),
    // torrent peer blocks, extractor streams (same HTTP path).
    val rateLimiter = RateLimiter()
    val dailyCounter = DailyCounter()
    private var lastDailyPersistBytes = 0L

    fun todayKey(): String {
        val c = java.util.Calendar.getInstance()
        return "%04d%02d%02d".format(c.get(java.util.Calendar.YEAR),
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH))
    }
    fun speedLimitBps(): Long = rateLimiter.limitBps
    fun dailyLimitBytes(): Long = dailyCounter.limitBytes
    fun dailyUsedBytes(): Long {
        dailyCounter.rollover(todayKey()); return dailyCounter.usedBytes
    }
    fun dailyLimitReached(): Boolean = dailyCounter.isReached(todayKey())

    fun setSpeedLimit(bps: Long) {
        rateLimiter.limitBps = bps
        rateLimiter.reset() // new cap applies live, no inherited wait
        persistLimits(); notifyUi()
    }
    fun setDailyLimit(bytes: Long) {
        dailyCounter.limitBytes = bytes
        persistLimits()
        if (dailyCounter.isReached(todayKey())) pauseAllForDailyLimit()
        else {
            // Raised/Off: daily-paused tasks stay paused for a
            // manual Resume, but the stale reason clears.
            synchronized(tasks) { for (t in tasks) if (t.dailyPaused) {
                t.dailyPaused = false; t.status = "Paused (tap Resume)" } }
            persist()
        }
        notifyUi()
    }

    /**
     * Pace [bytes] against the speed cap, sleeping in short
     * chunks so Pause/Cancel/daily-pause interrupt the wait.
     * Called BEFORE an HTTP read (bytes about to flow) and AFTER
     * a torrent block lands (socket already delivered it; the
     * wait delays the next block, closing the TCP window).
     */
    fun throttle(bytes: Long, stop: () -> Boolean) {
        var wait = rateLimiter.reserve(bytes)
        while (wait > 0 && !stop()) {
            val chunk = minOf(wait, 100L)
            Thread.sleep(chunk); wait -= chunk
        }
    }

    /** Count downloaded bytes toward today; crossing the daily
     *  cap pauses everything once, with a notification. */
    fun accountBytes(bytes: Long) {
        if (bytes <= 0) return
        val crossed = dailyCounter.add(bytes, todayKey())
        if (crossed) { persistLimits(); pauseAllForDailyLimit(); return }
        // Persist the counter at most every 1 MiB so a kill loses
        // little, without writing prefs on every 64 KiB read.
        if (dailyCounter.usedBytes - lastDailyPersistBytes >= 1024 * 1024) {
            lastDailyPersistBytes = dailyCounter.usedBytes
            persistLimits(); notifyUi()
        }
    }

    private fun pauseAllForDailyLimit() {
        var pausedAny = false
        synchronized(tasks) {
            for (t in tasks) {
                if (t.state == TaskState.RUNNING || t.state == TaskState.QUEUED) {
                    t.paused.set(true); t.dailyPaused = true
                    t.state = TaskState.PAUSED
                    t.status = "Daily limit reached — tap Resume to override today"
                    t.speedBps = 0; pausedAny = true
                }
            }
        }
        persist(); notifyUi()
        if (pausedAny) notifyDailyLimit()
    }

    private fun notifyDailyLimit() {
        if (!::app.isInitialized) return
        runCatching {
            val channelId = "grab_downloads"
            val nm = app.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
                NotificationChannel(channelId, "Grab downloads",
                    NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(app, 2,
                Intent(app, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(2, Notification.Builder(app, channelId)
                .setContentTitle("Grab — daily limit reached")
                .setContentText("Downloads paused. Resume in Grab to override today, " +
                    "or wait for the midnight reset.")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }

    private fun persistLimits() {
        if (!::app.isInitialized) return
        prefs().edit()
            .putLong("speedLimitBps", rateLimiter.limitBps)
            .putLong("dailyLimitBytes", dailyCounter.limitBytes)
            .putLong("dailyUsedBytes", dailyCounter.usedBytes)
            .putString("dailyDayKey", dailyCounter.dayKey)
            .putString("dailyOverrideDayKey", dailyCounter.overrideDayKey)
            .apply()
    }
    private lateinit var app: Context
    private val pool = Executors.newFixedThreadPool(2) // queue: max 2 at once
    private var restored = false

    fun init(context: Context) {
        app = context.applicationContext
        if (!restored) { restored = true; restore() }
    }

    fun stagingDir(): File = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Grab").apply { mkdirs() }

    fun enqueueHttp(
        url: String, title: String, fileName: String,
        headers: StreamHeaders? = null, sourceUrl: String? = null,
        optionLabel: String? = null, audioOnly: Boolean = false,
        companionUrl: String? = null
    ): GrabTask {
        val t = GrabTask(UUID.randomUUID().toString(), TaskKind.HTTP, url, title, fileName)
        t.headers = headers ?: StreamHeaders.default()
        t.sourceUrl = sourceUrl
        t.optionLabel = optionLabel
        t.audioOnly = audioOnly
        t.companionUrl = companionUrl
        add(t); return t
    }
    fun enqueueMagnet(uri: String): GrabTask {
        val mag = TorrentParse.parseMagnet(uri)
        val t = GrabTask(UUID.randomUUID().toString(), TaskKind.MAGNET, uri,
            mag.name ?: "Magnet download", mag.name ?: "torrent")
        add(t); return t
    }
    fun enqueueTorrentFile(bytes: ByteArray, displayName: String): GrabTask {
        val meta = TorrentParse.fromTorrentBytes(bytes)
        val dir = File(stagingDir(), "torrents").apply { mkdirs() }
        val f = File(dir, TorrentParse.hex(meta.infoHash) + ".torrent")
        f.writeBytes(bytes)
        val t = GrabTask(UUID.randomUUID().toString(), TaskKind.TORRENT, f.absolutePath, meta.name, meta.name)
        add(t); return t
    }

    private fun add(t: GrabTask) {
        synchronized(tasks) { tasks.add(0, t) }
        persist(); notifyUi(); startService()
        pool.submit { runTask(t) }
    }

    fun pause(t: GrabTask) {
        if (t.state == TaskState.RUNNING || t.state == TaskState.QUEUED) {
            t.paused.set(true); t.state = TaskState.PAUSED; t.status = "Paused"
            persist(); notifyUi()
        }
    }
    fun resume(t: GrabTask) {
        if (t.state == TaskState.PAUSED || t.state == TaskState.FAILED) {
            // V1.6: manual Resume after a daily-limit pause
            // overrides the cap for today only; tomorrow it
            // re-arms. After midnight the counter has reset, so
            // isReached is false and no override is recorded.
            if (dailyCounter.isReached(todayKey())) {
                dailyCounter.overrideToday(todayKey()); persistLimits()
            }
            t.dailyPaused = false
            t.paused.set(false); t.cancelled.set(false); t.error = null
            t.state = TaskState.QUEUED; t.status = "Queued"
            persist(); notifyUi(); startService()
            pool.submit { runTask(t) }
        }
    }
    fun cancel(t: GrabTask) {
        t.cancelled.set(true); t.paused.set(false)
        t.state = TaskState.CANCELLED; t.status = "Cancelled"
        persist(); notifyUi()
    }
    fun remove(t: GrabTask) {
        cancel(t)
        synchronized(tasks) { tasks.remove(t) }
        runCatching { partFile(t).delete() }
        runCatching { companionPartFile(t).delete() }
        runCatching { muxFile(t).delete() }
        persist(); notifyUi()
    }

    private fun partFile(t: GrabTask) = File(stagingDir(), t.id + ".part")
    private fun companionPartFile(t: GrabTask) = File(stagingDir(), t.id + ".audio.part")
    private fun muxFile(t: GrabTask) = File(stagingDir(), t.id + ".mux.mp4")

    private fun runTask(t: GrabTask) {
        if (t.cancelled.get()) return
        if (dailyCounter.isReached(todayKey())) {
            t.state = TaskState.PAUSED; t.paused.set(true); t.dailyPaused = true
            t.status = "Daily limit reached — tap Resume to override today"
            persist(); notifyUi(); return
        }
        if (wifiOnly && !onWifi()) {
            t.state = TaskState.PAUSED; t.paused.set(true)
            t.status = "Waiting for Wi-Fi (Wi-Fi only is on)"; persist(); notifyUi(); return
        }
        t.state = TaskState.RUNNING; t.status = "Starting"; notifyUi()
        try {
            when (t.kind) {
                TaskKind.HTTP -> runHttp(t)
                TaskKind.TORRENT, TaskKind.MAGNET -> runTorrent(t)
            }
            if (t.cancelled.get()) { t.state = TaskState.CANCELLED; t.status = "Cancelled" }
            else if (t.state != TaskState.PAUSED) { t.state = TaskState.DONE; t.status = "Done" }
        } catch (e: InterruptedException) {
            t.state = TaskState.CANCELLED; t.status = "Cancelled"
        } catch (e: Exception) {
            if (t.cancelled.get()) { t.state = TaskState.CANCELLED; t.status = "Cancelled" }
            else {
                t.state = TaskState.FAILED
                t.error = e.message ?: e.javaClass.simpleName
                t.status = "Failed: ${t.error}"
            }
        }
        t.speedBps = 0
        persist(); notifyUi()
    }

    private fun onWifi(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    // ---------- HTTP: multi-thread segments + resume ----------
    private data class Probe(
        val code: Int, val total: Long, val ranges: Boolean,
        val mime: String?, val dispositionName: String?
    )

    private fun probe(t: GrabTask, url: String, useRange: Boolean, knownTotal: Long): Probe {
        var total = knownTotal; var ranges = false
        var mime: String? = null; var dispositionName: String? = null
        val conn = open(t, url, if (useRange) "bytes=0-0" else null)
        val code = conn.responseCode
        mime = conn.contentType
        dispositionName = conn.getHeaderField("Content-Disposition")
            ?.substringAfter("filename=", "")?.trim('"', ' ', ';')?.ifBlank { null }
        if (code == 206) {
            ranges = true
            val cr = conn.getHeaderField("Content-Range") // bytes 0-0/12345
            total = cr?.substringAfter('/')?.toLongOrNull() ?: total
        } else if (code == 200) {
            total = conn.contentLengthLong.takeIf { it > 0 } ?: total
            ranges = conn.getHeaderField("Accept-Ranges")
                ?.contains("bytes", ignoreCase = true) == true && useRange
        }
        conn.disconnect()
        return Probe(code, total, ranges, mime, dispositionName)
    }

    /**
     * CDN refused even with page headers (expired signed URL is the
     * usual cause): re-read the page link once for a fresh stream +
     * fresh cookies, matching the quality/audio pick. Progress is
     * reset — mixing bytes from two encodes would corrupt the file.
     */
    private fun refreshStream(t: GrabTask): Boolean {
        val source = t.sourceUrl ?: return false
        if (!LinkExtractor.isPageLink(source)) return false
        t.status = "Stream refused — refreshing from page link"; notifyUi()
        val result = runCatching { LinkExtractor.extract(source) }.getOrNull()
            ?: return false
        val opt = result.options.firstOrNull { it.label == t.optionLabel }
            ?: result.options.firstOrNull { it.audioOnly == t.audioOnly }
            ?: result.options.firstOrNull() ?: return false
        t.url = opt.url
        t.companionUrl = opt.companionUrl
        t.headers = opt.headers
        t.optionLabel = opt.label
        t.segments = LongArray(0); t.segmentCount = 0
        t.downloaded = 0; t.total = 0
        t.companionSegments = LongArray(0); t.companionSegmentCount = 0
        t.companionDownloaded = 0; t.companionTotal = 0; t.videoTotal = 0
        runCatching { partFile(t).delete() }
        runCatching { companionPartFile(t).delete() }
        runCatching { muxFile(t).delete() }
        persist(); notifyUi()
        return true
    }

    /**
     * Download one stream part (primary or companion audio) with
     * segment resume. [segments] is mutated in place so the task's
     * persisted array stays live; [progressOffset] is bytes already
     * counted from the other part, for one combined progress bar.
     * Returns (total, mime).
     */
    private fun downloadPart(
        t: GrabTask, url: String, part: File, segments: LongArray,
        segmentCount: Int, knownTotal: Long, progressOffset: Long,
        allowRefresh: Boolean, label: String
    ): PartResult {
        var probeResult: Probe? = null
        var refreshed = false
        var currentUrl = url
        while (true) {
            var pr = runCatching { probe(t, currentUrl, useRange = true, knownTotal) }.getOrNull()
            if (pr != null && pr.code in setOf(400, 401, 403, 405, 410, 416)) {
                val plain = runCatching { probe(t, currentUrl, useRange = false, knownTotal) }.getOrNull()
                if (plain != null && plain.code in 200..299) pr = plain
            }
            if (allowRefresh && pr != null && pr.code in setOf(400, 401, 403, 410) &&
                !refreshed && refreshStream(t)) {
                refreshed = true
                // refreshStream reset both parts; restart as primary.
                throw StreamRefreshedException()
            }
            probeResult = pr
            break
        }
        val pr = probeResult
        if (pr != null && pr.code !in 200..299) throw IllegalStateException(
            "CDN refused the $label download (HTTP ${pr.code}) even with the page " +
            "headers/cookies" + if (t.sourceUrl != null)
                " — the stream link may have expired; re-share the page link to Grab"
            else " — the link may have expired or need login")
        val total = pr?.total ?: knownTotal
        val ranges = pr?.ranges ?: false
        if (!part.exists()) { part.parentFile?.mkdirs(); part.createNewFile() }
        if (total > 0) RandomAccessFile(part, "rw").use { if (it.length() < total) it.setLength(total) }

        var segCount = segmentCount
        if ((!ranges || total == 0L) && segCount > 1) {
            // Server will not range: one stream only. Bytes already
            // fetched in later segments cannot be trusted as a
            // prefix, so restart this part cleanly.
            if (segments.drop(1).any { it > 0 }) {
                segments.fill(0)
                runCatching { RandomAccessFile(part, "rw").use { it.setLength(0) } }
            }
            segCount = 1
        }
        val counter = AtomicLong(segments.take(segCount).sum())
        t.downloaded = progressOffset + counter.get()
        val speedTracker = SpeedTracker { bps -> t.speedBps = bps; notifyUi() }
        val errors = mutableListOf<Exception>()
        val threads = (0 until segCount).map { seg ->
            Thread {
                try {
                    downloadSegment(t, currentUrl, part, seg, segCount, total, ranges,
                        counter, speedTracker, segments, progressOffset)
                } catch (e: Exception) { synchronized(errors) { errors += e } }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        if (t.cancelled.get()) throw InterruptedException("Cancelled")
        if (errors.isNotEmpty()) {
            // V1.5 segment-refusal auto-heal. The probe above
            // (bytes=0-0) SUCCEEDS on a PO-token-capped YouTube
            // URL — only ranges past 1 MiB 403 — so probe-time
            // refresh never fired and old failed tasks looped
            // 403 on every Resume. If a segment was refused
            // (401/403/410) and the task still knows its page
            // link, re-extract once for fresh URLs and restart
            // via the existing StreamRefreshedException path.
            // allowRefresh is switched off for that restart
            // (runHttp), so this can never refresh-loop; if the
            // refresh itself fails, the original refusal stands.
            val refusal = errors.filterIsInstance<HttpRefusalException>()
                .firstOrNull()
            if (refusal != null && allowRefresh && !refreshed &&
                !t.paused.get() && t.sourceUrl != null &&
                refreshStream(t)) {
                refreshed = true
                throw StreamRefreshedException()
            }
            throw errors.first()
        }
        if (!t.paused.get() && total > 0 && counter.get() < total)
            throw IllegalStateException("Incomplete $label download (${counter.get()}/$total bytes)")
        return PartResult(total, pr?.mime, pr?.dispositionName)
    }

    private data class PartResult(val total: Long, val mime: String?, val dispositionName: String?)

    private class StreamRefreshedException : Exception()

    /** A segment's stream URL was refused (401/403/410) — typed
     *  so downloadPart can tell a healable refusal (re-extract
     *  from the page link) from a generic failure. */
    private class HttpRefusalException(val code: Int, message: String) :
        Exception(message)

    private fun segCountFor(total: Long, rangesHint: Boolean = true): Int =
        if (rangesHint && total > 2_000_000) 4 else 1

    private fun runHttp(t: GrabTask) {
        // A refused extracted stream re-extracts once (fresh signed
        // URLs for BOTH parts) and restarts cleanly. The restart
        // runs with allowRefresh=false: one refresh per run, so a
        // stream that still refuses after refreshing fails plainly
        // instead of refresh-looping.
        try {
            runHttpInner(t, allowRefresh = true)
        } catch (e: StreamRefreshedException) {
            runHttpInner(t, allowRefresh = false)
        }
    }

    private fun runHttpInner(t: GrabTask, allowRefresh: Boolean) {
        val part = partFile(t)
        val companion = t.companionUrl
        if (companion == null) {
            // Single stream: original V1.3 path.
            if (t.segmentCount == 0 || t.segments.size != t.segmentCount) {
                // Probe first to size segments like before.
                val pr = runCatching { probe(t, t.url, useRange = true, t.total) }.getOrNull()
                val total0 = pr?.total ?: t.total
                val sc = segCountFor(total0, pr?.ranges ?: false)
                t.segmentCount = sc; t.segments = LongArray(sc)
                if (sc == 1 && part.exists()) t.segments[0] = part.length()
                if (total0 > 0) t.total = total0
            }
            val res = downloadPart(t, t.url, part, t.segments,
                t.segmentCount, t.total, 0, allowRefresh = allowRefresh, label = "video")
            val total = res.total; val mime = res.mime
            if (res.dispositionName != null && t.fileName.startsWith("download")) {
                t.fileName = DownloadNaming.sanitizeTitle(
                    res.dispositionName.substringBeforeLast('.')) +
                    (res.dispositionName.substringAfterLast('.', "")
                        .let { if (it.isNotBlank()) ".$it" else "" })
            }
            if (t.paused.get()) { t.state = TaskState.PAUSED; t.status = "Paused"; persist(); return }
            if (total > 0) t.total = total
            val head = ByteArray(16)
            if (part.exists() && part.length() > 0)
                RandomAccessFile(part, "r").use { it.read(head) }
            t.fileName = DownloadNaming.ensureExtension(t.fileName,
                DownloadNaming.extFromMime(mime) ?: DownloadNaming.extFromMagic(head))
            t.status = "Saving to Download/Grab"; notifyUi()
            val (uri, path) = publish(part, t.fileName)
            t.resultUri = uri?.toString(); t.resultPath = path
            t.sha256 = sha256(part)
            part.delete()
            t.downloaded = if (t.total > 0) t.total else t.downloaded
            if (t.total == 0L) t.total = t.downloaded
            return
        }

        // Adaptive pair: video part + audio companion, then mux.
        val audioPart = companionPartFile(t)
        // Probe both up front for one honest combined total.
        if (t.videoTotal == 0L) {
            // Old persisted adaptive tasks stored video size in total.
            if (t.companionTotal == 0L && t.total > 0) t.videoTotal = t.total
            else {
                val pr = runCatching { probe(t, t.url, useRange = true, 0) }.getOrNull()
                if (pr != null && pr.total > 0) t.videoTotal = pr.total
            }
        }
        if (t.companionTotal == 0L) {
            val pr = runCatching { probe(t, companion, useRange = true, 0) }.getOrNull()
            if (pr != null && pr.total > 0) t.companionTotal = pr.total
        }
        val videoTotal = t.videoTotal
        val audioTotal = t.companionTotal
        if (videoTotal > 0 && audioTotal > 0) t.total = videoTotal + audioTotal
        if (t.segmentCount == 0 || t.segments.size != t.segmentCount) {
            val sc = segCountFor(videoTotal)
            t.segmentCount = sc; t.segments = LongArray(sc)
            if (sc == 1 && part.exists() && part.length() <= videoTotal)
                t.segments[0] = part.length()
        }
        if (t.companionSegmentCount == 0 ||
            t.companionSegments.size != t.companionSegmentCount) {
            val sc = segCountFor(audioTotal)
            t.companionSegmentCount = sc; t.companionSegments = LongArray(sc)
            if (sc == 1 && audioPart.exists() && audioPart.length() <= audioTotal)
                t.companionSegments[0] = audioPart.length()
        }
        val videoDone = videoTotal > 0 && t.segments.sum() >= videoTotal &&
            part.exists() && part.length() >= videoTotal
        if (!videoDone) {
            t.status = "Downloading video"; notifyUi()
            val res = downloadPart(t, t.url, part, t.segments,
                t.segmentCount, videoTotal, 0, allowRefresh = allowRefresh, label = "video")
            if (res.total > 0) {
                t.videoTotal = res.total
                if (t.companionTotal > 0) t.total = res.total + t.companionTotal
            }
            persist()
            if (t.paused.get()) { t.state = TaskState.PAUSED; t.status = "Paused"; persist(); return }
        }
        val audioDone = audioTotal > 0 && t.companionSegments.sum() >= audioTotal &&
            audioPart.exists() && audioPart.length() >= audioTotal
        if (!audioDone) {
            t.status = "Downloading audio"; notifyUi()
            val res = downloadPart(t, companion, audioPart, t.companionSegments,
                t.companionSegmentCount, audioTotal, t.videoTotal,
                allowRefresh = allowRefresh, label = "audio")
            if (res.total > 0) {
                t.companionTotal = res.total
                t.total = t.videoTotal + res.total
            }
            t.companionDownloaded = t.companionSegments.sum()
            persist()
            if (t.paused.get()) { t.state = TaskState.PAUSED; t.status = "Paused"; persist(); return }
        }
        if (t.cancelled.get()) throw InterruptedException("Cancelled")

        t.status = "Merging video + audio"; notifyUi()
        val muxed = muxFile(t)
        try {
            muxMp4(t, part, audioPart, muxed)
        } catch (e: Exception) {
            // Parts stay on disk: Resume retries only the merge.
            throw IllegalStateException(
                "Downloaded video and audio, but merging failed: " +
                "${e.message ?: e.javaClass.simpleName} — tap Resume to retry the merge")
        }
        t.fileName = DownloadNaming.ensureExtension(
            t.fileName.substringBeforeLast('.') + ".mp4", "mp4")
        t.status = "Saving to Download/Grab"; notifyUi()
        val (uri, path) = publish(muxed, t.fileName)
        t.resultUri = uri?.toString(); t.resultPath = path
        t.sha256 = sha256(muxed)
        part.delete(); audioPart.delete(); muxed.delete()
        t.total = t.videoTotal + t.companionTotal
        t.downloaded = t.total
        t.companionDownloaded = t.companionTotal
    }

    /**
     * Mux AVC video + AAC audio into one MP4 with the platform
     * MediaExtractor/MediaMuxer (no ffmpeg, APK stays tiny).
     * Samples interleave by presentation time.
     */
    private fun muxMp4(t: GrabTask, video: File, audio: File, out: File) {
        val vEx = android.media.MediaExtractor()
        val aEx = android.media.MediaExtractor()
        var muxer: android.media.MediaMuxer? = null
        try {
            vEx.setDataSource(video.absolutePath)
            aEx.setDataSource(audio.absolutePath)
            fun trackOf(ex: android.media.MediaExtractor, prefix: String): Int {
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i)
                        .getString(android.media.MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith(prefix)) return i
                }
                return -1
            }
            val vTrack = trackOf(vEx, "video/")
            val aTrack = trackOf(aEx, "audio/")
            require(vTrack >= 0) { "no video track in downloaded part" }
            require(aTrack >= 0) { "no audio track in downloaded part" }
            vEx.selectTrack(vTrack); aEx.selectTrack(aTrack)
            val vFmt = vEx.getTrackFormat(vTrack)
            val aFmt = aEx.getTrackFormat(aTrack)
            if (out.exists()) out.delete()
            muxer = android.media.MediaMuxer(out.absolutePath,
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vFmt)
            val aOut = muxer.addTrack(aFmt)
            if (vFmt.containsKey(android.media.MediaFormat.KEY_ROTATION))
                muxer.setOrientationHint(
                    vFmt.getInteger(android.media.MediaFormat.KEY_ROTATION))
            muxer.start()
            val maxBuf = maxOf(
                if (vFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
                    vFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                if (aFmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
                    aFmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                1024 * 1024)
            val buf = java.nio.ByteBuffer.allocate(maxBuf)
            val info = android.media.MediaCodec.BufferInfo()
            var vDone = false; var aDone = false
            while (!vDone || !aDone) {
                if (t.cancelled.get()) throw InterruptedException("Cancelled")
                val vTime = if (vDone) Long.MAX_VALUE else vEx.sampleTime
                val aTime = if (aDone) Long.MAX_VALUE else aEx.sampleTime
                if (vTime < 0) vDone = true
                if (aTime < 0) aDone = true
                if (vDone && aDone) break
                if (!vDone && (aDone || vTime <= aTime)) {
                    buf.clear()
                    val n = vEx.readSampleData(buf, 0)
                    if (n < 0) { vDone = true; continue }
                    info.set(0, n, vEx.sampleTime,
                        if (vEx.sampleFlags and
                            android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                            android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(vOut, buf, info)
                    vEx.advance()
                } else if (!aDone) {
                    buf.clear()
                    val n = aEx.readSampleData(buf, 0)
                    if (n < 0) { aDone = true; continue }
                    info.set(0, n, aEx.sampleTime,
                        if (aEx.sampleFlags and
                            android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                            android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(aOut, buf, info)
                    aEx.advance()
                }
            }
            muxer.stop()
        } finally {
            runCatching { muxer?.release() }
            vEx.release(); aEx.release()
        }
        require(out.exists() && out.length() > 0) { "merged file is empty" }
    }


    private fun downloadSegment(
        t: GrabTask, url: String, part: File, seg: Int, segCount: Int, total: Long,
        ranges: Boolean, counter: AtomicLong, speed: SpeedTracker,
        segments: LongArray, progressOffset: Long
    ) {
        val segStart = if (total > 0) total * seg / segCount else 0
        val segEnd = if (total > 0) (if (seg == segCount - 1) total else total * (seg + 1) / segCount) else Long.MAX_VALUE
        var pos = segStart + segments[seg]
        if (total > 0 && pos >= segEnd) return
        var attempt = 0
        while (true) {
            if (t.cancelled.get() || t.paused.get()) return
            try {
                // V1.5: cap every Range request at 4 MiB
                // (DownloadChunks). A segment bigger than the cap
                // is fetched as sequential chunks; finishing a
                // chunk loops below without counting as a retry.
                // Unknown total + single stream + resume offset
                // still ranges, capped the same way. No-range is
                // only for a fresh single stream the server would
                // not range (ranges=false): there is nothing to
                // chunk with if the server ignores Range anyway.
                val chunkEnd = when {
                    ranges && total > 0 ->
                        DownloadChunks.endInclusive(pos, segEnd) + 1
                    pos > 0 && segCount == 1 ->
                        if (total > 0) DownloadChunks.endInclusive(pos, segEnd) + 1
                        else pos + DownloadChunks.MAX_BYTES
                    else -> segEnd
                }
                val range = when {
                    ranges && total > 0 -> "bytes=$pos-${chunkEnd - 1}"
                    pos > 0 && segCount == 1 -> "bytes=$pos-${chunkEnd - 1}"
                    else -> null
                }
                val conn = open(t, url, range)
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    val msg = "Server refused (HTTP $code)" +
                        if (DownloadChunks.isRefusal(code) && t.sourceUrl != null)
                            " \u2014 tap Resume and Grab refreshes the stream from the page link"
                        else ""
                    // A refused signed URL will not heal by
                    // retrying it: fail this segment at once so
                    // downloadPart can re-extract (401/403/410)
                    // or report plainly, instead of burning the
                    // retry budget on the same dead URL.
                    if (DownloadChunks.isRefusal(code))
                        throw HttpRefusalException(code, msg)
                    throw IllegalStateException(msg)
                }
                var readEnd = chunkEnd
                if (range != null && code == 200) {
                    // Server ignored Range and is sending from
                    // byte 0. Single stream: restart from 0 and
                    // read the whole body (chunk cap cannot apply
                    // to a server that will not range; capping the
                    // read would loop re-requesting the same
                    // ignored range). Multi-segment: writing
                    // byte-0 data at this segment's offset would
                    // corrupt the file, so refuse honestly.
                    if (segCount > 1) {
                        conn.disconnect()
                        throw IllegalStateException(
                            "Server ignored the Range request (HTTP 200) " +
                            "for segment ${seg + 1} \u2014 cannot download in parts from this link")
                    }
                    if (pos > segStart) {
                        counter.addAndGet(-segments[seg]); segments[seg] = 0; pos = segStart
                    }
                    readEnd = segEnd
                }
                val raf = RandomAccessFile(part, "rw")
                raf.seek(pos)
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (t.cancelled.get() || t.paused.get()) break
                        val want = minOf(buf.size.toLong(), readEnd - pos).toInt()
                        if (want <= 0) break
                        // V1.6: pace before the read (shared cap
                        // across segments/tasks; companion audio
                        // uses this same path), count after it.
                        throttle(want.toLong()) {
                            t.cancelled.get() || t.paused.get() }
                        if (t.cancelled.get() || t.paused.get()) break
                        val n = input.read(buf, 0, want)
                        if (n < 0) break
                        accountBytes(n.toLong())
                        raf.write(buf, 0, n)
                        pos += n
                        segments[seg] = pos - segStart
                        t.downloaded = progressOffset + counter.addAndGet(n.toLong())
                        speed.add(n)
                        if (t.downloaded % (512 * 1024) < n) { persist(); notifyUi() }
                    }
                }
                raf.close(); conn.disconnect()
                if (t.cancelled.get() || t.paused.get()) return
                if (total > 0 && pos >= segEnd) return
                if (range != null && code == 206 && pos >= chunkEnd) {
                    // Chunk complete, segment not done: next chunk
                    // straight away — no retry count, no
                    // "Connection dropped", fresh retry budget.
                    attempt = 0
                    continue
                }
                if (total == 0L) return // EOF on an unknown-length stream
                throw IllegalStateException("Connection dropped")
            } catch (e: HttpRefusalException) {
                throw e
            } catch (e: Exception) {
                if (t.cancelled.get() || t.paused.get()) return
                attempt++
                if (attempt >= 4) throw e
                t.status = "Retrying segment ${seg + 1} ($attempt)"; notifyUi()
                Thread.sleep(1500L * attempt)
            }
        }
    }

    /**
     * Open a stream URL replaying the captured page headers on every
     * hop. Redirects are followed manually: HttpURLConnection's auto
     * follow drops Referer/Cookie on cross-host hops, which is
     * exactly what TikTok/FB CDNs check (HTTP 403). Set-Cookie from
     * each hop joins the task jar for later segments/resume.
     */
    private fun open(t: GrabTask, url: String, range: String?): HttpURLConnection {
        var current = url
        repeat(8) {
            val headers = t.headers ?: StreamHeaders.default()
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000
                instanceFollowRedirects = false
                headers.applyTo(this)
                if (range != null) setRequestProperty("Range", range)
            }
            val code = conn.responseCode
            val updated = headers.withResponseCookies(conn)
            if (updated != headers) { t.headers = updated; persist() }
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (!loc.isNullOrBlank()) {
                    current = URL(URL(current), loc).toString()
                    return@repeat
                }
            }
            return conn
        }
        throw IllegalStateException("Too many redirects — link may have expired")
    }

    // ---------- Torrent ----------
    private fun runTorrent(t: GrabTask) {
        val dir = File(stagingDir(), "torrent-" + t.id).apply { mkdirs() }
        val meta: TorrentMeta?
        val magnet: TorrentParse.Magnet?
        if (t.kind == TaskKind.TORRENT) {
            meta = TorrentParse.fromTorrentBytes(File(t.url).readBytes()); magnet = null
        } else {
            meta = null; magnet = TorrentParse.parseMagnet(t.url)
        }
        var lastBytes = 0L; var lastTime = System.currentTimeMillis()
        val engine = TorrentEngine(meta, magnet, dir, t.paused, t.cancelled,
            onBytes = { n -> accountBytes(n); throttle(n) { t.cancelled.get() || t.paused.get() } }) { done, total, peers, status ->
            t.downloaded = done; if (total > 0) t.total = total
            val now = System.currentTimeMillis()
            if (now - lastTime >= 1000) {
                t.speedBps = (done - lastBytes) * 1000 / (now - lastTime)
                lastBytes = done; lastTime = now
            }
            t.status = if (peers > 0) "$status · $peers peers" else status
            notifyUi()
        }
        val m = engine.run()
        if (t.paused.get()) { t.state = TaskState.PAUSED; t.status = "Paused"; persist(); return }
        t.title = m.name; t.fileName = m.name
        t.status = "Saving to Download/Grab"; notifyUi()
        var firstUri: Uri? = null; var firstPath: String? = null
        for ((file, relPath) in engine.stagedFiles(m)) {
            if (!file.exists()) continue
            val (uri, path) = publish(file, relPath)
            if (firstUri == null) { firstUri = uri; firstPath = path }
            if (m.files.size == 1) t.sha256 = sha256(file)
        }
        t.resultUri = firstUri?.toString(); t.resultPath = firstPath
        t.downloaded = m.totalLength; t.total = m.totalLength
    }

    // ---------- Publish to Download/Grab (MediaStore -> shows in Recent) ----------
    fun publish(src: File, relPath: String): Pair<Uri?, String?> {
        val name = relPath.substringAfterLast('/')
        val subDir = relPath.substringBeforeLast('/', "")
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT >= 29) {
            val rel = "Download/Grab" + if (subDir.isNotBlank()) "/$subDir" else ""
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, rel)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create file in Download/Grab")
            app.contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out, 128 * 1024) }
            } ?: throw IllegalStateException("Could not write to Download/Grab")
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
            app.contentResolver.update(uri, values, null, null)
            return uri to "$rel/$name"
        }
        @Suppress("DEPRECATION")
        val destDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Grab" + if (subDir.isNotBlank()) "/$subDir" else "").apply { mkdirs() }
        val dest = File(destDir, name)
        src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it, 128 * 1024) } }
        MediaScannerConnection.scanFile(app, arrayOf(dest.absolutePath), arrayOf(mime), null)
        return Uri.fromFile(dest) to dest.absolutePath
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private class SpeedTracker(private val onSpeed: (Long) -> Unit) {
        private var bytes = 0L; private var last = System.currentTimeMillis()
        @Synchronized fun add(n: Int) {
            bytes += n
            val now = System.currentTimeMillis()
            if (now - last >= 1000) { onSpeed(bytes * 1000 / (now - last)); bytes = 0; last = now }
        }
    }

    // ---------- Persistence (history + resume state) ----------
    private fun prefs() = app.getSharedPreferences("grab", Context.MODE_PRIVATE)

    @Synchronized
    fun persist() {
        if (!::app.isInitialized) return
        val arr = JSONArray()
        synchronized(tasks) {
            for (t in tasks.take(60)) {
                arr.put(JSONObject().apply {
                    put("id", t.id); put("kind", t.kind.name); put("url", t.url)
                    put("title", t.title); put("fileName", t.fileName)
                    put("state", when (t.state) {
                        TaskState.RUNNING, TaskState.QUEUED -> "PAUSED"
                        else -> t.state.name
                    })
                    put("downloaded", t.downloaded); put("total", t.total)
                    put("resultUri", t.resultUri ?: ""); put("resultPath", t.resultPath ?: "")
                    put("sha256", t.sha256 ?: "")
                    put("headers", t.headers?.encode() ?: "")
                    put("sourceUrl", t.sourceUrl ?: "")
                    put("optionLabel", t.optionLabel ?: "")
                    put("audioOnly", t.audioOnly)
                    put("companionUrl", t.companionUrl ?: "")
                    put("companionTotal", t.companionTotal)
                    put("companionDownloaded", t.companionDownloaded)
                    put("companionSegmentCount", t.companionSegmentCount)
                    put("companionSegments", JSONArray(t.companionSegments.toList()))
                    put("videoTotal", t.videoTotal)
                    put("segmentCount", t.segmentCount)
                    put("segments", JSONArray(t.segments.toList()))
                })
            }
        }
        prefs().edit().putString("tasks", arr.toString())
            .putBoolean("wifiOnly", wifiOnly)
            .putLong("speedLimitBps", rateLimiter.limitBps)
            .putLong("dailyLimitBytes", dailyCounter.limitBytes)
            .putLong("dailyUsedBytes", dailyCounter.usedBytes)
            .putString("dailyDayKey", dailyCounter.dayKey)
            .putString("dailyOverrideDayKey", dailyCounter.overrideDayKey)
            .apply()
    }

    private fun restore() {
        wifiOnly = prefs().getBoolean("wifiOnly", false)
        rateLimiter.limitBps = prefs().getLong("speedLimitBps", 0L)
        dailyCounter.limitBytes = prefs().getLong("dailyLimitBytes", 0L)
        dailyCounter.usedBytes = prefs().getLong("dailyUsedBytes", 0L)
        dailyCounter.dayKey = prefs().getString("dailyDayKey", "") ?: ""
        dailyCounter.overrideDayKey =
            prefs().getString("dailyOverrideDayKey", "") ?: ""
        dailyCounter.rollover(todayKey()) // midnight reset on launch
        lastDailyPersistBytes = dailyCounter.usedBytes
        val raw = prefs().getString("tasks", null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val t = GrabTask(o.getString("id"), TaskKind.valueOf(o.getString("kind")),
                    o.getString("url"), o.optString("title"), o.optString("fileName"))
                t.state = runCatching { TaskState.valueOf(o.optString("state")) }.getOrDefault(TaskState.PAUSED)
                t.downloaded = o.optLong("downloaded"); t.total = o.optLong("total")
                t.resultUri = o.optString("resultUri").ifBlank { null }
                t.resultPath = o.optString("resultPath").ifBlank { null }
                t.sha256 = o.optString("sha256").ifBlank { null }
                t.headers = StreamHeaders.decode(o.optString("headers"))
                t.sourceUrl = o.optString("sourceUrl").ifBlank { null }
                t.optionLabel = o.optString("optionLabel").ifBlank { null }
                t.audioOnly = o.optBoolean("audioOnly")
                t.companionUrl = o.optString("companionUrl").ifBlank { null }
                t.companionTotal = o.optLong("companionTotal")
                t.companionDownloaded = o.optLong("companionDownloaded")
                t.companionSegmentCount = o.optInt("companionSegmentCount")
                val csegs = o.optJSONArray("companionSegments")
                if (csegs != null) t.companionSegments =
                    LongArray(csegs.length()) { csegs.optLong(it) }
                t.videoTotal = o.optLong("videoTotal")
                t.segmentCount = o.optInt("segmentCount")
                val segs = o.optJSONArray("segments")
                if (segs != null) t.segments = LongArray(segs.length()) { segs.optLong(it) }
                t.status = when (t.state) {
                    TaskState.DONE -> "Done"; TaskState.PAUSED -> "Paused (tap Resume)"
                    TaskState.FAILED -> "Failed"; TaskState.CANCELLED -> "Cancelled"
                    else -> "Paused"
                }
                if (t.state == TaskState.RUNNING || t.state == TaskState.QUEUED) t.state = TaskState.PAUSED
                t.paused.set(t.state == TaskState.PAUSED)
                synchronized(tasks) { tasks += t }
            }
        }
    }

    fun updateWifiOnly(v: Boolean) { wifiOnly = v; persist() }

    private fun startService() {
        // Guarded start: on Android 12+ a background start can throw
        // ForegroundServiceStartNotAllowedException. The download
        // itself runs in this process pool either way; the service
        // is the keep-alive + notification, never a crash source.
        runCatching {
            val intent = Intent(app, GrabService::class.java)
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent)
            else app.startService(intent)
        }
    }

    private fun notifyUi() { listener?.invoke() }

    fun activeCount(): Int = synchronized(tasks) {
        tasks.count { it.state == TaskState.RUNNING || it.state == TaskState.QUEUED }
    }
}

/**
 * Download foreground service — the ONLY service in Grab.
 *
 * Crash class audited for V1.2 (Files V1.5.28 on Android 17:
 * ForegroundServiceDidNotStartInTime): startForeground() is the
 * first thing in BOTH onCreate and onStartCommand, before engine
 * init or any other work, with the notification channel created
 * before it. Typed dataSync (manifest permission + type match).
 * If the typed call is rejected, fall back to the untyped call
 * immediately rather than dying unpromoted.
 */
class GrabService : Service() {
    private val polling = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        promoteToForeground("Downloads ready")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote FIRST — before init/restore or anything that
        // could delay past the system's startForeground deadline.
        promoteToForeground(notificationText())
        GrabEngine.init(this)
        promoteToForeground(notificationText())
        if (polling.compareAndSet(false, true)) {
            Thread {
                try {
                    while (true) {
                        Thread.sleep(3000)
                        if (GrabEngine.activeCount() == 0) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                            break
                        }
                        promoteToForeground(notificationText())
                    }
                } catch (e: InterruptedException) {
                    // service going away; nothing to clean up
                } finally {
                    polling.set(false)
                }
            }.start()
        }
        return START_STICKY
    }

    private fun notificationText(): String {
        val active = runCatching { GrabEngine.activeCount() }.getOrDefault(0)
        return if (active > 0) "Downloading ($active active)" else "Downloads ready"
    }

    private fun promoteToForeground(text: String) {
        val channelId = "grab_downloads"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(channelId, "Grab downloads",
                NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val active = runCatching { GrabEngine.activeCount() }.getOrDefault(0)
        val notif: Notification = Notification.Builder(this, channelId)
            .setContentTitle("Grab")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open)
            .setOngoing(active > 0)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notif,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else startForeground(1, notif)
        } catch (e: Exception) {
            // Typed promotion rejected (type/permission mismatch on a
            // future Android): untyped is still a promotion, which
            // is what the deadline actually checks.
            runCatching { startForeground(1, notif) }
        }
    }
}
