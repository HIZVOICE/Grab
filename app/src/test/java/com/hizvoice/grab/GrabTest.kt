package com.hizvoice.grab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrabTest {
    @Test fun bencodeRoundTrip() {
        val encoded = Bencode.encode(mapOf("name" to "test", "length" to 12345L,
            "list" to listOf("a", "b")))
        val dict = Bencode.parse(encoded) as BDict
        assertEquals("test", (dict["name"] as BStr).text())
        assertEquals(12345L, (dict["length"] as BInt).v)
        assertEquals(2, (dict["list"] as BList).items.size)
    }

    @Test fun torrentParseSingleFile() {
        val piece = ByteArray(20) { 1 }
        val info = mapOf("name" to "movie.mp4", "length" to 1000L,
            "piece length" to 16384L, "pieces" to piece)
        val torrent = Bencode.encode(mapOf("announce" to "udp://tracker.example:1337/announce",
            "info" to info))
        val meta = TorrentParse.fromTorrentBytes(torrent)
        assertEquals("movie.mp4", meta.name)
        assertEquals(1000L, meta.totalLength)
        assertEquals(1, meta.pieceCount)
        assertEquals(20, meta.infoHash.size)
        assertTrue(meta.trackers.first().startsWith("udp://"))
    }

    @Test fun torrentParseMultiFile() {
        val info = mapOf("name" to "album", "piece length" to 16384L,
            "pieces" to ByteArray(40),
            "files" to listOf(
                mapOf("length" to 100L, "path" to listOf("a.mp3")),
                mapOf("length" to 200L, "path" to listOf("sub", "b.mp3"))))
        val meta = TorrentParse.fromTorrentBytes(Bencode.encode(mapOf("info" to info)))
        assertEquals(300L, meta.totalLength)
        assertEquals("album/sub/b.mp3", meta.files[1].path)
        assertEquals(100L, meta.files[1].offset)
    }

    @Test fun magnetParse() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val mag = TorrentParse.parseMagnet(
            "magnet:?xt=urn:btih:$hash&dn=My%20Video&tr=udp%3A%2F%2Ftracker.example%3A1337%2Fannounce")
        assertEquals(hash, TorrentParse.hex(mag.infoHash))
        assertEquals("My Video", mag.name)
        assertTrue(mag.trackers.any { it.contains("tracker.example") })
        assertTrue(mag.trackers.size > 1) // default trackers added
    }

    @Test fun namingExtensionFix() {
        assertEquals("video.mp4", DownloadNaming.ensureExtension("video", "mp4"))
        assertEquals("video.mp4", DownloadNaming.ensureExtension("video.bin", "mp4"))
        assertEquals("video.mkv", DownloadNaming.ensureExtension("video.mkv", "mp4"))
        assertEquals("mp4", DownloadNaming.extFromMagic(
            byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()))
    }

    @Test fun tiktokUrlUnescape() {
        // Phone bug V1: TikTok playAddr embeds \u002F, host became "u002f"
        val raw = "https:\\u002F\\u002Fv16-webapp-prime.tiktok.com\\u002Fvideo\\u002Ftos\\u002Fabc.mp4?a=1\\u0026b=2"
        val decoded = LinkExtractor.unescape(raw)
        assertEquals(
            "https://v16-webapp-prime.tiktok.com/video/tos/abc.mp4?a=1&b=2", decoded)
        assertEquals("v16-webapp-prime.tiktok.com", java.net.URL(decoded).host)
        // double-escaped + uppercase/lowercase mix + \/ form
        assertEquals("https://x.com/a?b=1&c=2",
            LinkExtractor.unescape("https:\\\\u002f\\\\u002Fx.com\\u002Fa?b=1\\u0026c=2"))
        assertEquals("https://x.com/a",
            LinkExtractor.unescape("https:\\/\\/x.com\\/a"))
    }

    @Test fun pageLinkDetection() {
        assertTrue(LinkExtractor.isPageLink("https://www.tiktok.com/@x/video/123"))
        assertTrue(LinkExtractor.isPageLink("https://youtu.be/abc12345678"))
    }

    @Test fun streamHeadersCarryToConnection() {
        // V1.2 phone bug: extracted TikTok CDN URL downloaded without
        // the page identity -> HTTP 403. Every field must land on the
        // actual connection (probe/segment/resume all use applyTo).
        val h = StreamHeaders(
            userAgent = StreamHeaders.MOBILE_UA,
            referer = "https://www.tiktok.com/@x/video/123",
            cookie = "ttwid=abc; msToken=xyz",
            accept = "*/*",
            acceptLanguage = "en-US,en;q=0.9",
            origin = "https://www.tiktok.com")
        val conn = java.net.URL("https://v16-webapp-prime.tiktok.com/video.mp4")
            .openConnection() as java.net.HttpURLConnection
        h.applyTo(conn)
        assertEquals(StreamHeaders.MOBILE_UA, conn.getRequestProperty("User-Agent"))
        assertEquals("https://www.tiktok.com/@x/video/123",
            conn.getRequestProperty("Referer"))
        assertEquals("ttwid=abc; msToken=xyz", conn.getRequestProperty("Cookie"))
        assertEquals("*/*", conn.getRequestProperty("Accept"))
        assertEquals("en-US,en;q=0.9", conn.getRequestProperty("Accept-Language"))
        conn.disconnect()
    }

    @Test fun cookieJarMergeAndPersist() {
        var h = StreamHeaders(cookie = "a=1; b=2")
        h = h.withSetCookies(listOf(
            "b=3; Path=/; HttpOnly", "c=4; Domain=.tiktok.com", "a=; Max-Age=0"))
        assertEquals("b=3; c=4", h.cookie)
        // encode/decode = pause/resume/app-restart persistence
        val restored = StreamHeaders.decode(h.copy(
            referer = "https://www.tiktok.com/@x/video/123").encode())
        assertEquals("b=3; c=4", restored?.cookie)
        assertEquals("https://www.tiktok.com/@x/video/123", restored?.referer)
        assertEquals(StreamHeaders.MOBILE_UA, restored?.userAgent)
        assertEquals(null, StreamHeaders.decode(""))
        assertEquals(null, StreamHeaders.decode("not-base64!!"))
    }

    @Test fun forStreamSetsPageReferer() {
        val page = StreamHeaders(accept = StreamHeaders.PAGE_ACCEPT, cookie = "x=1")
        val stream = page.forStream("https://www.tiktok.com/@x/video/123")
        assertEquals("https://www.tiktok.com/@x/video/123", stream.referer)
        assertEquals("*/*", stream.accept)
        assertEquals("x=1", stream.cookie)
        assertEquals(page.userAgent, stream.userAgent)
    }

    @Test fun updateVersionCompare() {
        assertTrue(UpdateCheck.compareVersions("1.10", "1.9") > 0)
        assertTrue(UpdateCheck.compareVersions("v1.2", "1.2.0") == 0)
        assertTrue(UpdateCheck.compareVersions("1.1", "1.2") < 0)
        val body = """{"tag_name":"v1.3","html_url":"https://github.com/HIZVOICE/Grab/releases/tag/v1.3"}"""
        val r = UpdateCheck.evaluate(body, "1.2")
        assertEquals(UpdateKind.UPDATE_AVAILABLE, r.kind)
        assertTrue(r.url!!.endsWith("/v1.3"))
        assertEquals(UpdateKind.UP_TO_DATE, UpdateCheck.evaluate(body, "1.3").kind)
        // Public repo, tokenless: newer tag reads as update from 1.3 too
        assertEquals(UpdateKind.UPDATE_AVAILABLE,
            UpdateCheck.evaluate(body, "1.2").kind)
    }

    @Test fun youtubeClientChainNoRetiredClient() {
        // V1.4: ANDROID 19.09.37 retired (HTTP 400). Chain order
        // ANDROID -> IOS -> ANDROID_VR, current versions only.
        assertEquals(listOf("ANDROID", "IOS", "ANDROID_VR"),
            LinkExtractor.ytClients.map { it.name })
        assertEquals(listOf("20.10.38", "20.10.4", "1.65.10"),
            LinkExtractor.ytClients.map { it.version })
        assertTrue(LinkExtractor.ytClients.none { it.version == "19.09.37" })
    }

    @Test fun youtubeAdaptivePairsAvcWithM4a() {
        // Current clients: adaptive-only. AVC video must pair with
        // best M4A as companion (Engine muxes), AV01 skipped,
        // Audio only = best M4A, qualities high -> low.
        val adaptive = listOf(
            LinkExtractor.YtFormat("https://v/1080", "video/mp4; codecs=\"avc1.640020\"", 1080, 650000, "1080p"),
            LinkExtractor.YtFormat("https://v/1080av01", "video/mp4; codecs=\"av01.0.08M.08\"", 1080, 390000, "1080p"),
            LinkExtractor.YtFormat("https://v/720", "video/mp4; codecs=\"avc1.64001F\"", 720, 410000, "720p"),
            LinkExtractor.YtFormat("https://a/low", "audio/mp4; codecs=\"mp4a.40.5\"", 0, 50000),
            LinkExtractor.YtFormat("https://a/best", "audio/mp4; codecs=\"mp4a.40.2\"", 0, 131000))
        val opts = LinkExtractor.youtubeOptions(emptyList(), adaptive, StreamHeaders.default())
        assertEquals(listOf("Normal \u00b7 1080p", "Normal \u00b7 720p", "Audio only"),
            opts.map { it.label })
        assertEquals("https://a/best", opts[0].companionUrl)
        assertEquals("https://a/best", opts[1].companionUrl)
        assertEquals("mp4", opts[0].ext)
        assertTrue(opts[2].audioOnly)
        assertEquals("https://a/best", opts[2].url)
        assertEquals(null, opts[2].companionUrl)
    }

    @Test fun youtubeMuxedWinsPerHeight() {
        val muxed = listOf(LinkExtractor.YtFormat(
            "https://v/mux720", "video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"", 720, 900000, "720p"))
        val adaptive = listOf(
            LinkExtractor.YtFormat("https://v/720", "video/mp4; codecs=\"avc1.64001F\"", 720, 410000, "720p"),
            LinkExtractor.YtFormat("https://a/best", "audio/mp4; codecs=\"mp4a.40.2\"", 0, 131000))
        val opts = LinkExtractor.youtubeOptions(muxed, adaptive, StreamHeaders.default())
        assertEquals("https://v/mux720", opts[0].url)
        assertEquals(null, opts[0].companionUrl)
    }

    @Test fun youtubeNoPairableAudioLabelledNoSound() {
        val adaptive = listOf(
            LinkExtractor.YtFormat("https://v/720", "video/mp4; codecs=\"avc1.64001F\"", 720, 410000, "720p"),
            LinkExtractor.YtFormat("https://a/opus", "audio/webm; codecs=\"opus\"", 0, 160000))
        val opts = LinkExtractor.youtubeOptions(emptyList(), adaptive, StreamHeaders.default())
        assertEquals("Normal \u00b7 720p (no sound)", opts[0].label)
        assertEquals(null, opts[0].companionUrl)
        assertEquals("Audio only", opts[1].label)
    }

    @Test fun youtubeErrorsPlainNeverBareUrl() {
        val bot = LinkExtractor.youtubeError("LOGIN_REQUIRED",
            "Sign in to confirm you\u2019re not a bot", null)
        assertTrue(bot.contains("bot-checking"))
        val http = LinkExtractor.youtubeError(null, null, 400)
        assertTrue(http.contains("HTTP 400"))
        for (msg in listOf(bot, http,
            LinkExtractor.youtubeError("UNPLAYABLE", null, null),
            LinkExtractor.youtubeError(null, null, null)))
            assertTrue(!msg.contains("youtubei") && !msg.contains("http"))
    }
}
