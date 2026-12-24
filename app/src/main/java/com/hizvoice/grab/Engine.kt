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
    val createdAt: Long = System.currentTimeMillis()
    val progress: Float get() = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
}

object GrabEngine {
    val tasks = mutableListOf<GrabTask>()
    @Volatile var listener: (() -> Unit)? = null
    @Volatile var wifiOnly: Boolean = false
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
        optionLabel: String? = null, audioOnly: Boolean = false
    ): GrabTask {
        val t = GrabTask(UUID.randomUUID().toString(), TaskKind.HTTP, url, title, fileName)
        t.headers = headers ?: StreamHeaders.default()
        t.sourceUrl = sourceUrl
        t.optionLabel = optionLabel
        t.audioOnly = audioOnly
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
        persist(); notifyUi()
    }

    private fun partFile(t: GrabTask) = File(stagingDir(), t.id + ".part")

    private fun runTask(t: GrabTask) {
        if (t.cancelled.get()) return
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

    private fun probe(t: GrabTask, useRange: Boolean): Probe {
        var total = t.total; var ranges = false
        var mime: String? = null; var dispositionName: String? = null
        val conn = open(t, t.url, if (useRange) "bytes=0-0" else null)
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
        t.headers = opt.headers
        t.optionLabel = opt.label
        t.segments = LongArray(0); t.segmentCount = 0
        t.downloaded = 0; t.total = 0
        runCatching { partFile(t).delete() }
        persist(); notifyUi()
        return true
    }

    private fun runHttp(t: GrabTask) {
        val part = partFile(t)
        // Probe with the captured page headers. Some CDNs refuse a
        // Range probe but serve a plain GET; try plain before failing.
        // A refused probe on an extracted stream triggers one
        // re-extract from the source page (fresh signed URL/cookies).
        var probeResult: Probe? = null
        var refreshed = false
        while (true) {
            var pr = runCatching { probe(t, useRange = true) }.getOrNull()
            if (pr != null && pr.code in setOf(400, 401, 403, 405, 410, 416)) {
                val plain = runCatching { probe(t, useRange = false) }.getOrNull()
                if (plain != null && plain.code in 200..299) pr = plain
            }
            if (pr != null && pr.code in setOf(400, 401, 403, 410) &&
                !refreshed && refreshStream(t)) {
                refreshed = true
                continue
            }
            probeResult = pr
            break
        }
        val pr = probeResult
        if (pr != null && pr.code !in 200..299) throw IllegalStateException(
            "CDN refused the download (HTTP ${pr.code}) even with the page " +
            "headers/cookies" + if (t.sourceUrl != null)
                " — the stream link may have expired; re-share the page link to Grab"
            else " — the link may have expired or need login")
        var total = pr?.total ?: t.total
        val ranges = pr?.ranges ?: false
        val mime = pr?.mime
        val dispositionName = pr?.dispositionName
        if (total > 0) t.total = total
        if (dispositionName != null && t.fileName.startsWith("download")) {
            t.fileName = DownloadNaming.sanitizeTitle(dispositionName.substringBeforeLast('.')) +
                (dispositionName.substringAfterLast('.', "").let { if (it.isNotBlank()) ".$it" else "" })
        }
        val magicExt = { DownloadNaming.extFromMime(mime) }
        t.fileName = DownloadNaming.ensureExtension(t.fileName, magicExt())

        val segCount = if (ranges && total > 2_000_000) 4 else 1
        if (t.segmentCount != segCount || t.segments.size != segCount) {
            t.segmentCount = segCount; t.segments = LongArray(segCount)
            if (segCount == 1 && part.exists()) t.segments[0] = part.length()
        }
        if (!part.exists()) { part.parentFile?.mkdirs(); part.createNewFile() }
        if (total > 0) RandomAccessFile(part, "rw").use { if (it.length() < total) it.setLength(total) }

        val downloadedCounter = AtomicLong(t.segments.sum())
        t.downloaded = downloadedCounter.get()
        val speedTracker = SpeedTracker { bps -> t.speedBps = bps; notifyUi() }
        val errors = mutableListOf<Exception>()
        val threads = (0 until segCount).map { seg ->
            Thread {
                try { downloadSegment(t, part, seg, segCount, total, ranges, downloadedCounter, speedTracker) }
                catch (e: Exception) { synchronized(errors) { errors += e } }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        if (t.cancelled.get()) throw InterruptedException("Cancelled")
        if (t.paused.get()) { t.state = TaskState.PAUSED; t.status = "Paused"; persist(); return }
        if (errors.isNotEmpty()) throw errors.first()
        if (total > 0 && downloadedCounter.get() < total)
            throw IllegalStateException("Incomplete download (${downloadedCounter.get()}/$total bytes)")

        // Extension from magic bytes if still generic
        val head = ByteArray(16)
        RandomAccessFile(part, "r").use { it.read(head) }
        t.fileName = DownloadNaming.ensureExtension(t.fileName, DownloadNaming.extFromMagic(head))
        t.status = "Saving to Download/Grab"; notifyUi()
        val (uri, path) = publish(part, t.fileName)
        t.resultUri = uri?.toString(); t.resultPath = path
        t.sha256 = sha256(part)
        part.delete()
        t.downloaded = if (total > 0) total else downloadedCounter.get()
        if (t.total == 0L) t.total = t.downloaded
    }

    private fun downloadSegment(
        t: GrabTask, part: File, seg: Int, segCount: Int, total: Long,
        ranges: Boolean, counter: AtomicLong, speed: SpeedTracker
    ) {
        val segStart = if (total > 0) total * seg / segCount else 0
        val segEnd = if (total > 0) (if (seg == segCount - 1) total else total * (seg + 1) / segCount) else Long.MAX_VALUE
        var pos = segStart + t.segments[seg]
        if (total > 0 && pos >= segEnd) return
        var attempt = 0
        while (true) {
            if (t.cancelled.get() || t.paused.get()) return
            try {
                val range = when {
                    ranges && total > 0 -> "bytes=$pos-${segEnd - 1}"
                    pos > 0 && segCount == 1 -> "bytes=$pos-"
                    else -> null
                }
                val conn = open(t, t.url, range)
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException(
                        "Server refused (HTTP $code)" +
                        if (code in setOf(401, 403, 410) && t.sourceUrl != null)
                            " — tap Resume and Grab refreshes the stream from the page link"
                        else "")
                }
                if (pos > segStart && code == 200 && segCount == 1) {
                    // server ignored Range: restart single stream
                    counter.addAndGet(-t.segments[seg]); t.segments[seg] = 0; pos = segStart
                }
                val raf = RandomAccessFile(part, "rw")
                raf.seek(pos)
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (t.cancelled.get() || t.paused.get()) break
                        val want = if (total > 0) minOf(buf.size.toLong(), segEnd - pos).toInt() else buf.size
                        if (want <= 0) break
                        val n = input.read(buf, 0, want)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        pos += n
                        t.segments[seg] = pos - segStart
                        t.downloaded = counter.addAndGet(n.toLong())
                        speed.add(n)
                        if (t.downloaded % (512 * 1024) < n) { persist(); notifyUi() }
                    }
                }
                raf.close(); conn.disconnect()
                if (t.cancelled.get() || t.paused.get()) return
                if (total == 0L || pos >= segEnd) return
                throw IllegalStateException("Connection dropped")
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
        val engine = TorrentEngine(meta, magnet, dir, t.paused, t.cancelled) { done, total, peers, status ->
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
                    put("segmentCount", t.segmentCount)
                    put("segments", JSONArray(t.segments.toList()))
                })
            }
        }
        prefs().edit().putString("tasks", arr.toString())
            .putBoolean("wifiOnly", wifiOnly).apply()
    }

    private fun restore() {
        wifiOnly = prefs().getBoolean("wifiOnly", false)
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
