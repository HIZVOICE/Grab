package com.hizvoice.grab

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Headers captured while extracting a stream, carried to EVERY
 * download path (probe, each segment, pause/resume, retry, quality
 * and audio picks). Phone bug behind V1.2: TikTok page fetch sent a
 * browser UA but the extracted CDN URL was then downloaded with
 * different/no Referer, cookies or Accept, so the CDN answered
 * HTTP 403; the page itself sometimes answered HTTP 400 to a bare
 * request. The stream must be fetched as the same "browser" that
 * read the page.
 */
data class StreamHeaders(
    val userAgent: String = MOBILE_UA,
    val referer: String? = null,
    val cookie: String? = null,
    val accept: String? = "*/*",
    val acceptLanguage: String? = "en-US,en;q=0.9",
    val origin: String? = null
) {
    fun applyTo(conn: HttpURLConnection) {
        if (userAgent.isNotBlank()) conn.setRequestProperty("User-Agent", userAgent)
        referer?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("Referer", it) }
        cookie?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("Cookie", it) }
        accept?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("Accept", it) }
        acceptLanguage?.takeIf { it.isNotBlank() }
            ?.let { conn.setRequestProperty("Accept-Language", it) }
        origin?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("Origin", it) }
    }

    /** Merge Set-Cookie response headers into the jar (new wins). */
    fun withSetCookies(setCookies: List<String>): StreamHeaders {
        if (setCookies.isEmpty()) return this
        val jar = LinkedHashMap<String, String>()
        cookie?.split(';')?.forEach { part ->
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) jar[kv[0]] = kv[1]
        }
        for (sc in setCookies) {
            val first = sc.substringBefore(';').trim()
            val kv = first.split('=', limit = 2)
            if (kv.size != 2 || kv[0].isBlank()) continue
            if (kv[1].isBlank()) jar.remove(kv[0]) else jar[kv[0]] = kv[1]
        }
        var merged = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (merged.length > 8000) merged = merged.take(8000).substringBeforeLast(';')
        return copy(cookie = merged.ifBlank { null })
    }

    fun withResponseCookies(conn: HttpURLConnection): StreamHeaders {
        val all = mutableListOf<String>()
        conn.headerFields.forEach { (k, v) ->
            if (k != null && k.equals("Set-Cookie", ignoreCase = true)) all += v
        }
        return withSetCookies(all)
    }

    /** Headers for the stream itself: page is the Referer, Accept opens up. */
    fun forStream(finalPageUrl: String): StreamHeaders =
        copy(referer = finalPageUrl, accept = "*/*")

    /** Opaque persistence form (survives pause / app restart / retry). */
    fun encode(): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        return listOf(userAgent, referer ?: "", cookie ?: "", accept ?: "",
            acceptLanguage ?: "", origin ?: "")
            .joinToString(".") { enc.encodeToString(it.toByteArray(Charsets.UTF_8)) }
    }

    companion object {
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val PAGE_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"

        fun default(): StreamHeaders = StreamHeaders()

        fun decode(raw: String?): StreamHeaders? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val dec = Base64.getUrlDecoder()
                val parts = raw.split('.')
                fun field(i: Int): String? = parts.getOrNull(i)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { String(dec.decode(it), Charsets.UTF_8) }
                    ?.ifBlank { null }
                StreamHeaders(
                    userAgent = field(0) ?: MOBILE_UA,
                    referer = field(1), cookie = field(2),
                    accept = field(3) ?: "*/*",
                    acceptLanguage = field(4), origin = field(5)
                )
            }.getOrNull()
        }
    }
}

/** What the picker pill says: clean stream, ordinary stream, audio. */
enum class ExtractKind { NO_WATERMARK, NORMAL, AUDIO }

/** One downloadable stream found on a page link, with its headers. */
data class ExtractOption(
    val label: String, val url: String, val ext: String,
    val audioOnly: Boolean = false,
    val headers: StreamHeaders = StreamHeaders.default(),
    val kind: ExtractKind = if (audioOnly) ExtractKind.AUDIO else ExtractKind.NORMAL,
    // V1.4 adaptive YouTube: video-only stream + this M4A audio
    // companion; Engine downloads both and muxes to one MP4.
    val companionUrl: String? = null
)
data class ExtractResult(
    val title: String, val options: List<ExtractOption>,
    val sourceUrl: String = ""
)

/**
 * Grab page-link extractor (reused from Files V1.5.27 work) (yt-dlp style, own code, no extra
 * dependency: NewPipeExtractor is GPL-3.0 and would relicense the
 * whole app; youtubedl-android bundles Python+ffmpeg, far too big).
 * YouTube via InnerTube player API; TikTok/Facebook/Instagram/X and
 * generic pages via og:/twitter: meta + embedded JSON stream URLs.
 * Public posts only: login walls, private posts and DRM fail with a
 * plain message. Direct file links never come here.
 *
 * V1.2: every option carries the exact UA / Referer / cookies /
 * Accept-Language that read the page, and page fetch retries the
 * TikTok HTTP 400 with alternate UA, seeded root cookies and a
 * query-stripped URL before giving up.
 */
object LinkExtractor {
    private val pageHosts = listOf(
        "youtube.com", "youtu.be", "tiktok.com", "facebook.com", "fb.watch",
        "instagram.com", "twitter.com", "x.com", "vimeo.com", "dailymotion.com",
        "soundcloud.com", "twitch.tv", "reddit.com", "bilibili.com"
    )
    fun isPageLink(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        return pageHosts.any { host == it || host.endsWith(".$it") }
    }
    fun extract(url: String): ExtractResult {
        val host = URL(url).host.lowercase()
        return if (host.contains("youtube") || host.contains("youtu.be")) youtube(url) else generic(url)
    }

    // V1.5: answering /player is not enough — the stream URL must
    // serve the WHOLE file. Proven on Hizvoice's video
    // DurT2xVHO5c, 2026-12-25 (audio itag 140, 2,728,647 B): the
    // V1.4 chain ANDROID 20.10.38 / IOS 20.10.4 / ANDROID_VR
    // returned URLs capped at the first 1 MiB — range 0-1048575
    // answered 206, every range starting at >=1048576 and every
    // no-range GET answered 403, so segment 1 finished and the
    // rest died at exactly 1 MiB (his screenshot: seg 1 done at
    // 24%, seg 2+ HTTP 403). Cause: GVS PO-token enforcement —
    // yt-dlp marks android/ios/android_vr GVS PO token required,
    // and android_vr formats have 403'd outright since
    // 2026-08-17, so ANDROID_VR is dropped and ANDROID/IOS go
    // last (versions updated to yt-dlp's current pins).
    // IOS_PRODUCER is first because it was PROVEN end-to-end on
    // that same video, even from a datacenter IP: adaptive AVC
    // 1080p-144p + mp4a only, and full downloads completed
    // (audio sequential + parallel-4 segments, video 720p
    // 7,115,771 B sequential). No-range GETs were heavily
    // throttled (86 s vs 3.3 s ranged), so Engine always ranges
    // in capped chunks. TVHTML5 (Samsung) and VISIONOS are
    // yt-dlp's no-PO-token defaults; they bot-checked from the
    // datacenter probe, so they are unproven fallbacks kept
    // after producer, before the 1 MiB-capped clients.
    // A client that bot-checks (LOGIN_REQUIRED), refuses HTTP,
    // or returns no streams falls through to the next; errors
    // are plain words, never a bare endpoint URL.
    data class YtClient(
        val name: String, val version: String, val userAgent: String,
        val extra: Map<String, Any> = emptyMap()
    )
    val ytClients = listOf(
        YtClient("IOS_PRODUCER", "0.147.945",
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2",
                "osName" to "iPhone", "osVersion" to "18.3.2.22D82",
                "userAgent" to
                    "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)")),
        YtClient("TVHTML5", "5.20260707",
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
            mapOf("deviceMake" to "Samsung", "deviceModel" to "UKS9800",
                "osName" to "Tizen", "osVersion" to "2.4.0",
                "userAgent" to
                    "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1")),
        YtClient("VISIONOS", "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            mapOf("deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
                "osName" to "visionOS", "osVersion" to "26.5.23O471",
                "userAgent" to
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15")),
        YtClient("ANDROID", "21.26.364",
            "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
            mapOf("androidSdkVersion" to 30, "osName" to "Android",
                "osVersion" to "11",
                "userAgent" to
                    "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip")),
        YtClient("IOS", "21.26.4",
            "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2",
                "osName" to "iPhone", "osVersion" to "18.3.2.22D82",
                "userAgent" to
                    "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"))
    )

    /** One InnerTube format, reduced to what pairing needs. */
    data class YtFormat(
        val url: String, val mime: String, val height: Int = 0,
        val bitrate: Int = 0, val qualityLabel: String = ""
    )

    /**
     * Build picker options from muxed + adaptive formats.
     * Muxed wins per height (no merge needed); otherwise AVC
     * (avc1) video pairs with the best M4A (mp4a) audio as a
     * companion the Engine muxes in. No pairable audio -> the
     * video pill is honestly labelled "(no sound)".
     */
    fun youtubeOptions(
        muxed: List<YtFormat>, adaptive: List<YtFormat>,
        headers: StreamHeaders
    ): List<ExtractOption> {
        val audios = adaptive.filter { it.mime.startsWith("audio") }
        val bestM4a = audios.filter {
            it.mime.contains("audio/mp4") && it.mime.contains("mp4a")
        }.maxByOrNull { it.bitrate }
        val bestAudio = bestM4a ?: audios.maxByOrNull { it.bitrate }

        data class Cand(val height: Int, val opt: ExtractOption, val muxed: Boolean)
        val cands = mutableListOf<Cand>()
        for (f in muxed) {
            if (f.url.isBlank() || !f.mime.startsWith("video")) continue
            val h = if (f.height > 0) f.height
                else f.qualityLabel.filter { it.isDigit() }.toIntOrNull() ?: 0
            val label = f.qualityLabel.ifBlank { if (h > 0) "${h}p" else "video" }
            cands += Cand(h, ExtractOption("Normal \u00b7 $label", f.url,
                DownloadNaming.extFromMime(f.mime) ?: "mp4", headers = headers), true)
        }
        for (f in adaptive) {
            if (f.url.isBlank() || !f.mime.startsWith("video/mp4") ||
                !f.mime.contains("avc1")) continue
            val h = if (f.height > 0) f.height
                else f.qualityLabel.filter { it.isDigit() }.toIntOrNull() ?: 0
            val label = f.qualityLabel.ifBlank { if (h > 0) "${h}p" else "video" }
            val opt = if (bestM4a != null) ExtractOption(
                "Normal \u00b7 $label", f.url, "mp4", headers = headers,
                companionUrl = bestM4a.url)
            else ExtractOption("Normal \u00b7 $label (no sound)", f.url, "mp4",
                headers = headers)
            cands += Cand(h, opt, false)
        }
        val byHeight = cands.groupBy { it.height }.values.map { group ->
            group.firstOrNull { it.muxed } ?: group.first()
        }.sortedByDescending { it.height }.take(6)
        val opts = byHeight.map { it.opt }.toMutableList()
        bestAudio?.let {
            opts += ExtractOption("Audio only", it.url,
                DownloadNaming.extFromMime(it.mime) ?: "m4a",
                true, headers, ExtractKind.AUDIO)
        }
        return opts
    }

    /** Plain-words YouTube failure; never leaks the endpoint URL. */
    fun youtubeError(status: String?, reason: String?, http: Int?): String = when {
        status == "LOGIN_REQUIRED" ->
            "YouTube is bot-checking this connection (sign-in required) — try again on mobile data or another network"
        status == "AGE_VERIFICATION_REQUIRED" || reason?.contains("age", true) == true ->
            "That YouTube video is age-restricted and needs sign-in"
        status == "UNPLAYABLE" || status == "ERROR" ->
            reason?.ifBlank { null }?.let { "YouTube says: $it" }
                ?: "That YouTube video is unavailable (private, removed, or region-blocked)"
        http != null -> "YouTube refused the stream request (HTTP $http)"
        !reason.isNullOrBlank() -> "YouTube says: $reason"
        else -> "YouTube returned no downloadable streams (login/age/DRM protected?)"
    }

    private fun youtube(url: String): ExtractResult {
        val id = Regex("""(?:v=|youtu\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{6,})""").find(url)?.groupValues?.get(1)
            ?: throw IllegalStateException("Could not find the video id in that YouTube link")
        var lastError = youtubeError(null, null, null)
        for (client in ytClients) {
            try {
                return youtubeWithClient(url, id, client)
            } catch (e: IllegalStateException) {
                lastError = e.message ?: lastError
            } catch (e: Exception) {
                lastError = "Could not reach YouTube (${e.message ?: "network error"})"
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun youtubeWithClient(url: String, id: String, client: YtClient): ExtractResult {
        val clientJson = JSONObject()
            .put("clientName", client.name).put("clientVersion", client.version)
            .put("hl", "en").put("gl", "US")
        client.extra.forEach { (k, v) -> clientJson.put(k, v) }
        val body = JSONObject().put("videoId", id)
            .put("context", JSONObject().put("client", clientJson))
            .put("playbackContext", JSONObject().put("contentPlaybackContext",
                JSONObject().put("html5Preference", "HTML5_PREF_WANTS")))
        val conn = (URL("https://www.youtube.com/youtubei/v1/player").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 20000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", client.userAgent)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            setRequestProperty("Origin", "https://www.youtube.com")
            setRequestProperty("Referer", url)
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        if (code !in 200..299) {
            // Read the error body so the connection closes cleanly;
            // the message stays plain (old Files bug showed the URL).
            runCatching { conn.errorStream?.bufferedReader()?.readText() }
            conn.disconnect()
            throw IllegalStateException(youtubeError(null, null, code))
        }
        // Same identity for googlevideo: client UA + cookies + Referer.
        val headers = StreamHeaders(
            userAgent = client.userAgent, referer = url, accept = "*/*",
            origin = "https://www.youtube.com"
        ).withResponseCookies(conn)
        val json = JSONObject(conn.inputStream.bufferedReader().readText())
        conn.disconnect()
        val title = json.optJSONObject("videoDetails")?.optString("title")?.ifBlank { null } ?: "YouTube video"
        val playability = json.optJSONObject("playabilityStatus")
        val sd = json.optJSONObject("streamingData")
        fun formats(key: String): List<YtFormat> {
            val arr = sd?.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val f = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = unescape(f.optString("url"))
                if (u.isBlank()) null else YtFormat(u, f.optString("mimeType"),
                    f.optInt("height"), f.optInt("bitrate"), f.optString("qualityLabel"))
            }
        }
        val opts = youtubeOptions(formats("formats"), formats("adaptiveFormats"), headers)
        if (opts.isEmpty()) throw IllegalStateException(youtubeError(
            playability?.optString("status")?.ifBlank { null },
            playability?.optString("reason")?.ifBlank { null }, null))
        return ExtractResult(title, opts, url)
    }

    private class PageHttpException(val code: Int) : IOException("HTTP $code")
    private data class PageFetch(val html: String, val finalUrl: String, val headers: StreamHeaders)
    private data class Attempt(val userAgent: String, val seedCookies: Boolean, val stripQuery: Boolean)

    private fun generic(url: String): ExtractResult {
        val host = URL(url).host.lowercase()
        val isTikTok = host == "tiktok.com" || host.endsWith(".tiktok.com")
        val attempts = mutableListOf(
            Attempt(StreamHeaders.MOBILE_UA, seedCookies = false, stripQuery = false),
            Attempt(StreamHeaders.DESKTOP_UA, seedCookies = false, stripQuery = false),
            Attempt(StreamHeaders.MOBILE_UA, seedCookies = true, stripQuery = false),
            Attempt(StreamHeaders.DESKTOP_UA, seedCookies = true, stripQuery = false)
        )
        if (isTikTok && url.contains('?'))
            attempts += Attempt(StreamHeaders.MOBILE_UA, seedCookies = true, stripQuery = true)

        var lastError: Exception? = null
        var sawEmptyPage = false
        for (attempt in attempts) {
            val target = if (attempt.stripQuery) url.substringBefore('?') else url
            try {
                val page = fetchPage(target, attempt)
                val (title, opts) = parsePage(page)
                if (opts.isNotEmpty()) return ExtractResult(title, opts, url)
                // 200 but no streams = bot/captcha wall page; another
                // identity may get the real page, so keep trying.
                sawEmptyPage = true
            } catch (e: PageHttpException) {
                lastError = e
                // TikTok answers bare requests with 400; 401/403/429
                // and 5xx are also worth another identity. A real
                // 404/410 will not heal by retrying.
                if (e.code !in setOf(400, 401, 403, 408, 429, 500, 502, 503, 504)) break
            } catch (e: IOException) {
                lastError = e
            }
        }
        if (sawEmptyPage) throw IllegalStateException(
            "No video found on that page — it may need login, be private, or use DRM streaming")
        val code = (lastError as? PageHttpException)?.code
        throw IllegalStateException(
            if (code != null) "Page refused access (HTTP $code) after retries — login/private post, or the site is blocking this connection"
            else "Could not read that page: ${lastError?.message ?: "network error"}")
    }

    /** Fetch a page like a browser: full headers, cookie jar across
     *  redirects, gzip, optional root-cookie seeding (TikTok 400). */
    private fun fetchPage(url: String, attempt: Attempt): PageFetch {
        var headers = StreamHeaders(
            userAgent = attempt.userAgent, accept = StreamHeaders.PAGE_ACCEPT)
        val origin = runCatching {
            val u = URL(url); "${u.protocol}://${u.host}"
        }.getOrDefault(url)
        if (attempt.seedCookies) {
            // Visit the site root first so the page request carries
            // the cookies a real browser would already hold.
            runCatching {
                val seed = (URL("$origin/").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12000; readTimeout = 15000
                    instanceFollowRedirects = false
                    headers.applyTo(this)
                    setRequestProperty("Accept-Encoding", "gzip")
                    setRequestProperty("Upgrade-Insecure-Requests", "1")
                }
                seed.responseCode
                headers = headers.withResponseCookies(seed)
                seed.disconnect()
            }
        }
        var current = url
        var referer = "$origin/"
        repeat(8) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 20000
                instanceFollowRedirects = false
                headers.copy(referer = referer).applyTo(this)
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Upgrade-Insecure-Requests", "1")
                setRequestProperty("Sec-Fetch-Dest", "document")
                setRequestProperty("Sec-Fetch-Mode", "navigate")
                setRequestProperty("Sec-Fetch-Site", "none")
                setRequestProperty("Sec-Fetch-User", "?1")
            }
            val code = conn.responseCode
            headers = headers.withResponseCookies(conn)
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location"); conn.disconnect()
                if (loc.isNullOrBlank()) throw PageHttpException(code)
                referer = current
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code != 200) { conn.disconnect(); throw PageHttpException(code) }
            val raw = if (conn.contentEncoding?.contains("gzip", ignoreCase = true) == true)
                GZIPInputStream(conn.inputStream) else conn.inputStream
            val html = raw.use { input ->
                val buf = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (out.size() < 6_000_000) {
                    val n = input.read(buf); if (n < 0) break
                    // V1.6: page bytes count toward the daily
                    // limit too (streams count in Engine segments).
                    GrabEngine.accountBytes(n.toLong())
                    out.write(buf, 0, n)
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            conn.disconnect()
            return PageFetch(html, current, headers)
        }
        throw IllegalStateException("Page redirect loop — link may have expired")
    }

    private fun parsePage(page: PageFetch): Pair<String, List<ExtractOption>> {
        val html = page.html
        val title = meta(html, "og:title") ?: meta(html, "twitter:title")
            ?: Regex("""<title[^>]*>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.trim()
            ?: "Download"
        // Priority buckets: no-watermark stream first. TikTok
        // playAddr is the clean stream, downloadAddr is watermarked;
        // og:video used to jump the queue and could be either.
        val buckets = List(4) { mutableListOf<String>() }
        listOf("playAddr", "play_addr", "play_url", "browser_native_hd_url").forEach { field ->
            Regex(""""$field"\s*:\s*"([^"]+)"""")
                .findAll(html).forEach { buckets[0] += unescape(it.groupValues[1]) }
        }
        Regex(""""UrlList"\s*:\s*\[\s*"([^"]+)"""")
            .findAll(html).forEach { buckets[0] += unescape(it.groupValues[1]) }
        listOf("og:video", "og:video:url", "og:video:secure_url", "twitter:player:stream", "og:audio")
            .forEach { p -> meta(html, p)?.let { buckets[1] += it } }
        listOf("contentUrl", "video_url").forEach { field ->
            Regex(""""$field"\s*:\s*"([^"]+)"""")
                .findAll(html).forEach { buckets[1] += unescape(it.groupValues[1]) }
        }
        listOf("browser_native_sd_url", "downloadAddr", "download_addr").forEach { field ->
            Regex(""""$field"\s*:\s*"([^"]+)"""")
                .findAll(html).forEach { buckets[2] += unescape(it.groupValues[1]) }
        }
        // Search raw + decoded page: TikTok embeds URLs as
        // https:\u002F\u002Fhost\u002F... which the raw regex misses.
        listOf(html, unescape(html)).forEach { text ->
            Regex("""https?:\\?/\\?/[^"'\\ ]+\.(?:mp4|m3u8)(?:\?[^"'\\ ]*)?""").findAll(text).take(20)
                .forEach { buckets[3] += unescape(it.value) }
        }
        val streamHeaders = page.headers.forStream(page.finalUrl)
        // Bucket 0 = clean/no-watermark fields (playAddr & friends);
        // every other bucket is a Normal stream (og:video, SD,
        // downloadAddr may carry a watermark). Keep the best bucket
        // per URL so the picker pills tell the truth.
        val seen = LinkedHashMap<String, ExtractKind>()
        buckets.forEachIndexed { bucket, urls ->
            val kind = if (bucket == 0) ExtractKind.NO_WATERMARK else ExtractKind.NORMAL
            for (u in urls) {
                val clean = u.trim()
                if (clean.startsWith("http") && !clean.contains(".m3u8") && clean !in seen)
                    seen[clean] = kind
            }
        }
        val counts = mutableMapOf<ExtractKind, Int>()
        val opts = seen.entries.take(6).map { (u, kind) ->
            val n = (counts[kind] ?: 0) + 1; counts[kind] = n
            val base = if (kind == ExtractKind.NO_WATERMARK) "No watermark" else "Normal"
            ExtractOption(if (n == 1) base else "$base $n", u, "mp4",
                headers = streamHeaders, kind = kind)
        }
        return unescape(title) to opts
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
