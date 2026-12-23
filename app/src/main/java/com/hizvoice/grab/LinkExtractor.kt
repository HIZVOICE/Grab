package com.hizvoice.grab

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** One downloadable stream found on a page link. */
data class ExtractOption(val label: String, val url: String, val ext: String, val audioOnly: Boolean = false)
data class ExtractResult(val title: String, val options: List<ExtractOption>)

/**
 * Grab page-link extractor (reused from Files V1.5.27 work) (yt-dlp style, own code, no extra
 * dependency: NewPipeExtractor is GPL-3.0 and would relicense the
 * whole app; youtubedl-android bundles Python+ffmpeg, far too big).
 * YouTube via InnerTube player API; TikTok/Facebook/Instagram/X and
 * generic pages via og:/twitter: meta + embedded JSON stream URLs.
 * Public posts only: login walls, private posts and DRM fail with a
 * plain message. Direct file links never come here.
 */
object LinkExtractor {
    private val pageHosts = listOf(
        "youtube.com", "youtu.be", "tiktok.com", "facebook.com", "fb.watch",
        "instagram.com", "twitter.com", "x.com", "vimeo.com", "dailymotion.com",
        "soundcloud.com", "twitch.tv", "reddit.com", "bilibili.com"
    )
    fun isPageLink(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        if (pageHosts.any { host == it || host.endsWith(".$it") }) return true
        val path = url.substringBefore('?').lowercase()
        val fileExt = listOf(".mp4",".mkv",".webm",".mp3",".m4a",".apk",".zip",".pdf",".jpg",".png",".gif",".mov",".avi",".flac",".ogg",".wav",".7z",".rar",".tar",".gz",".iso",".img")
        return false && !fileExt.any { path.endsWith(it) }
    }
    fun extract(url: String): ExtractResult {
        val host = URL(url).host.lowercase()
        return if (host.contains("youtube") || host.contains("youtu.be")) youtube(url) else generic(url)
    }
    private fun youtube(url: String): ExtractResult {
        val id = Regex("""(?:v=|youtu\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{6,})""").find(url)?.groupValues?.get(1)
            ?: throw IllegalStateException("Could not find the video id in that YouTube link")
        val body = JSONObject().put("videoId", id).put("context", JSONObject().put("client",
            JSONObject().put("clientName", "ANDROID").put("clientVersion", "19.09.37").put("androidSdkVersion", 30)))
        val conn = (URL("https://www.youtube.com/youtubei/v1/player").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 20000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val json = JSONObject(conn.inputStream.bufferedReader().readText())
        val title = json.optJSONObject("videoDetails")?.optString("title")?.ifBlank { null } ?: "YouTube video"
        val sd = json.optJSONObject("streamingData") ?: throw IllegalStateException(
            json.optJSONObject("playabilityStatus")?.optString("reason")?.ifBlank { null }
                ?: "YouTube returned no streams (login/age/DRM protected?)")
        val opts = mutableListOf<ExtractOption>()
        val muxed = sd.optJSONArray("formats")
        if (muxed != null) for (i in 0 until muxed.length()) {
            val f = muxed.getJSONObject(i); val u = unescape(f.optString("url")); if (u.isBlank()) continue
            val mime = f.optString("mimeType"); val ext = DownloadNaming.extFromMime(mime) ?: "mp4"
            opts += ExtractOption("Video ${f.optString("qualityLabel").ifBlank { f.optInt("height").toString() + "p" }}", u, ext)
        }
        val adaptive = sd.optJSONArray("adaptiveFormats")
        var bestAudio: ExtractOption? = null; var bestBitrate = -1
        if (adaptive != null) for (i in 0 until adaptive.length()) {
            val f = adaptive.getJSONObject(i); val u = unescape(f.optString("url")); if (u.isBlank()) continue
            val mime = f.optString("mimeType")
            if (mime.startsWith("audio") && f.optInt("bitrate") > bestBitrate) {
                bestBitrate = f.optInt("bitrate")
                bestAudio = ExtractOption("Audio only", u, DownloadNaming.extFromMime(mime) ?: "m4a", true)
            }
        }
        bestAudio?.let { opts += it }
        if (opts.isEmpty()) throw IllegalStateException("No downloadable streams found (protected video?)")
        return ExtractResult(title, opts.distinctBy { it.label })
    }
    private fun generic(url: String): ExtractResult {
        var current = url; var html = ""
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 20000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val code = conn.responseCode
            if (code in 301..308) { val loc = conn.getHeaderField("Location"); conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Page redirect failed (HTTP $code)")
                current = URL(URL(current), loc).toString(); return@repeat }
            if (code != 200) throw IllegalStateException("Page refused access (HTTP $code) — login/private post?")
            html = conn.inputStream.bufferedReader().use { it.readText().take(4_000_000) }
            return@repeat
        }
        val title = meta(html, "og:title") ?: meta(html, "twitter:title")
            ?: Regex("""<title[^>]*>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.trim()
            ?: "Download"
        val urls = LinkedHashSet<String>()
        listOf("og:video", "og:video:url", "og:video:secure_url", "twitter:player:stream", "og:audio").forEach { p ->
            meta(html, p)?.let { urls += it }
        }
        // Embedded JSON stream fields (TikTok playAddr, FB/IG video_versions, X variants)
        // No-watermark first: TikTok playAddr is the clean stream,
        // downloadAddr carries the watermark. Order = preference.
        listOf("playAddr", "play_url", "browser_native_hd_url", "video_url",
            "contentUrl", "browser_native_sd_url", "downloadAddr").forEach { field ->
            Regex(""""$field"\s*:\s*"([^"]+)"""")
                .findAll(html).forEach { urls += unescape(it.groupValues[1]) }
        }
        // Search raw + decoded page: TikTok embeds URLs as
        // https:\u002F\u002Fhost\u002F... which the raw regex misses.
        listOf(html, unescape(html)).forEach { page ->
            Regex("""https?:\\?/\\?/[^"'\\ ]+\.(?:mp4|m3u8)(?:\?[^"'\\ ]*)?""").findAll(page).take(20)
                .forEach { urls += unescape(it.value) }
        }
        val opts = urls.map { it.trim() }.filter { it.startsWith("http") && !it.contains(".m3u8") }
            .distinct().take(6).mapIndexed { i, u ->
                ExtractOption(if (i == 0) "Video (best / no watermark if exposed)" else "Video option ${i + 1}", u, "mp4")
            }
        if (opts.isEmpty()) throw IllegalStateException(
            "No video found on that page — it may need login, be private, or use DRM streaming")
        return ExtractResult(unescape(title), opts)
    }
    private fun meta(html: String, prop: String): String? {
        val patterns = listOf(
            Regex("""<meta[^>]+(?:property|name)=["']${Regex.escape(prop)}["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']${Regex.escape(prop)}["']""", RegexOption.IGNORE_CASE))
        return patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.get(1) }?.let { unescape(it) }
    }
    /**
     * Decode JSON/HTML escapes in extracted URLs and titles.
     * TikTok/FB/IG embed stream URLs as https:\u002F\u002Fhost\u002F...
     * (sometimes double-escaped \\u002F); without decoding \u002F the
     * downloader parses host "u002f" and DNS fails (phone bug V1).
     */
    fun unescape(s: String): String {
        var out = s
        // \uXXXX and \\uXXXX (any hex case), repeat for double-escaping
        repeat(2) {
            out = Regex("""\\+u([0-9a-fA-F]{4})""").replace(out) {
                it.groupValues[1].toInt(16).toChar().toString()
            }
        }
        return out.replace("\\/", "/").replace("\\\"", "\"")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("""&#(\d+);""")) { it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: it.value }
            .replace(Regex("""&#x([0-9a-fA-F]+);""")) { it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value }
    }
}

/** Filename + extension logic: MIME, magic bytes, sanitized title. */
object DownloadNaming {
    fun sanitizeTitle(title: String): String =
        title.replace(Regex("""[/\\:*?"<>|\u0000-\u001f]"""), " ").replace(Regex("""\s+"""), " ").trim().take(80).ifBlank { "download" }
    fun fileName(title: String, ext: String): String = sanitizeTitle(title) + "." + ext.lowercase().trim('.')
    fun extFromMime(mime: String?): String? {
        val m = mime?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return mapOf("video/mp4" to "mp4", "video/webm" to "webm", "video/x-matroska" to "mkv",
            "video/quicktime" to "mov", "video/x-msvideo" to "avi", "audio/mpeg" to "mp3",
            "audio/mp4" to "m4a", "audio/webm" to "webm", "audio/ogg" to "ogg", "audio/flac" to "flac",
            "audio/wav" to "wav", "audio/x-wav" to "wav", "image/jpeg" to "jpg", "image/png" to "png",
            "image/gif" to "gif", "image/webp" to "webp", "application/pdf" to "pdf",
            "application/zip" to "zip", "application/vnd.android.package-archive" to "apk",
            "application/x-7z-compressed" to "7z", "application/x-rar-compressed" to "rar")[m]
    }
    /** Magic-byte sniff of the first bytes; null if unknown. */
    fun extFromMagic(b: ByteArray): String? {
        fun at(off: Int, s: String) = b.size >= off + s.length && String(b, off, s.length, Charsets.US_ASCII) == s
        fun hex(vararg v: Int) = b.size >= v.size && v.indices.all { (b[it].toInt() and 0xFF) == v[it] }
        return when {
            at(4, "ftyp") -> if (at(8, "M4A") || at(8, "M4B")) "m4a" else "mp4"
            hex(0x1A, 0x45, 0xDF, 0xA3) -> "webm"
            at(0, "ID3") || hex(0xFF, 0xFB) || hex(0xFF, 0xF3) -> "mp3"
            at(0, "OggS") -> "ogg"; at(0, "fLaC") -> "flac"
            at(0, "RIFF") && at(8, "WAVE") -> "wav"; at(0, "RIFF") && at(8, "AVI ") -> "avi"
            at(0, "RIFF") && at(8, "WEBP") -> "webp"
            hex(0xFF, 0xD8, 0xFF) -> "jpg"; hex(0x89, 0x50, 0x4E, 0x47) -> "png"
            at(0, "GIF8") -> "gif"; at(0, "%PDF") -> "pdf"
            hex(0x50, 0x4B, 0x03, 0x04) -> "zip"
            hex(0x37, 0x7A, 0xBC, 0xAF) -> "7z"; at(0, "Rar!") -> "rar"
            else -> null
        }
    }
    /** Add/replace extension when name has none or a generic one. */
    fun ensureExtension(name: String, ext: String?): String {
        if (ext.isNullOrBlank()) return name
        val dot = name.lastIndexOf('.')
        val cur = if (dot > 0) name.substring(dot + 1).lowercase() else ""
        if (cur == ext.lowercase()) return name
        if (cur.isEmpty() || cur in setOf("bin", "download", "tmp", "part")) {
            val base = if (dot > 0) name.substring(0, dot) else name
            return "$base.${ext.lowercase()}"
        }
        return name // real extension already, trust it
    }
}
