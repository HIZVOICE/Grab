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

    @Test fun youtubeClientChainProducerFirstNoVr() {
        // V1.5: V1.4's ANDROID/IOS/ANDROID_VR URLs were capped
        // at 1 MiB by GVS PO-token enforcement (range past
        // 1048576 -> HTTP 403, proven 2026-12-25). Producer
        // first (proven full downloads), no-POT TV/VisionOS
        // fallbacks, capped ANDROID/IOS last, ANDROID_VR gone.
        assertEquals(
            listOf("IOS_PRODUCER", "TVHTML5", "VISIONOS", "ANDROID", "IOS"),
            LinkExtractor.ytClients.map { it.name })
        assertEquals(
            listOf("0.147.945", "5.20260707", "1.02", "21.26.364", "21.26.4"),
            LinkExtractor.ytClients.map { it.version })
        assertTrue(LinkExtractor.ytClients.none { it.name == "ANDROID_VR" })
        assertTrue(LinkExtractor.ytClients.none { it.version == "19.09.37" })
        // Producer identity exactly as proven; every client
        // carries device/os fields + userAgent in its context.
        val producer = LinkExtractor.ytClients.first()
        assertEquals("Apple", producer.extra["deviceMake"])
        assertEquals("iPhone16,2", producer.extra["deviceModel"])
        assertEquals("iPhone", producer.extra["osName"])
        assertEquals("18.3.2.22D82", producer.extra["osVersion"])
        assertEquals(producer.userAgent, producer.extra["userAgent"])
        for (c in LinkExtractor.ytClients)
            assertEquals(c.userAgent, c.extra["userAgent"])
        val tv = LinkExtractor.ytClients[1]
        assertEquals("Samsung", tv.extra["deviceMake"])
        assertEquals("UKS9800", tv.extra["deviceModel"])
        assertEquals("Tizen", tv.extra["osName"])
        val vision = LinkExtractor.ytClients[2]
        assertEquals("RealityDevice17,1", vision.extra["deviceModel"])
        assertEquals("visionOS", vision.extra["osName"])
        assertEquals("26.5.23O471", vision.extra["osVersion"])
    }

    @Test fun rangeChunksCappedAt4MiB() {
        // V1.5: no Range request may exceed 4 MiB, and a chunk
        // never crosses its segment end.
        assertEquals(4L * 1024 * 1024, DownloadChunks.MAX_BYTES)
        // Big segment: chunk is exactly the cap.
        assertEquals(4L * 1024 * 1024 - 1,
            DownloadChunks.endInclusive(0, 100L * 1024 * 1024))
        assertEquals(10L * 1024 * 1024 + 4L * 1024 * 1024 - 1,
            DownloadChunks.endInclusive(10L * 1024 * 1024, 100L * 1024 * 1024))
        // Segment end wins near the finish (2,728,647 B audio:
        // last segment chunk ends at total - 1, not past it).
        assertEquals(2728646L, DownloadChunks.endInclusive(2046485L, 2728647L))
        assertEquals(99L, DownloadChunks.endInclusive(0, 100L))
        // Healable refusals only.
        assertTrue(DownloadChunks.isRefusal(401))
        assertTrue(DownloadChunks.isRefusal(403))
        assertTrue(DownloadChunks.isRefusal(410))
        assertTrue(!DownloadChunks.isRefusal(404))
        assertTrue(!DownloadChunks.isRefusal(500))
        assertTrue(!DownloadChunks.isRefusal(206))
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

    @Test fun speedLimitOffNeverWaits() {
        val r = RateLimiter { 0L }
        assertEquals(0L, r.reserve(10_000_000L))
        assertEquals(0L, r.reserve(0L))
    }

    @Test fun speedLimitAggregateSchedule() {
        // 100 KB/s cap, frozen clock: four 64 KiB segment reads
        // share ONE schedule, so waits grow by 65536*1000/102400
        // = 640 ms each — aggregate 100 KB/s, not 4x that.
        var now = 0L
        val r = RateLimiter { now }
        r.limitBps = 100L * 1024
        assertEquals(0L, r.reserve(64L * 1024))
        assertEquals(640L, r.reserve(64L * 1024))
        assertEquals(1280L, r.reserve(64L * 1024))
        assertEquals(1920L, r.reserve(64L * 1024))
        // Time passing drains the schedule.
        now = 2560L
        assertEquals(0L, r.reserve(64L * 1024))
        // Live change: raising the cap + reset drops booked wait.
        r.limitBps = 2L * 1024 * 1024; r.reset()
        assertEquals(0L, r.reserve(64L * 1024))
        // Small torrent block still books ceil time at low cap.
        val r2 = RateLimiter { 0L }; r2.limitBps = 100L * 1024
        r2.reserve(16384L)
        assertEquals(160L, r2.reserve(16384L))
    }

    @Test fun dailyCounterCrossingFiresOnce() {
        val d = DailyCounter()
        d.limitBytes = 100L * 1024 * 1024
        assertTrue(!d.add(50L * 1024 * 1024, "20270101"))
        assertTrue(!d.isReached("20270101"))
        assertTrue(d.add(50L * 1024 * 1024, "20270101")) // crossing
        assertTrue(d.isReached("20270101"))
        assertTrue(!d.add(1024L, "20270101")) // no second fire
        assertEquals(100L * 1024 * 1024 + 1024L, d.usedBytes)
    }

    @Test fun dailyCounterOverrideAndMidnightReset() {
        val d = DailyCounter()
        d.limitBytes = 1000L
        assertTrue(d.add(1000L, "20270101"))
        d.overrideToday("20270101") // manual Resume
        assertTrue(!d.isReached("20270101"))
        assertTrue(!d.add(5000L, "20270101")) // override holds today
        // Midnight: usage resets, override clears, limit re-arms.
        assertTrue(d.rollover("20270102"))
        assertEquals(0L, d.usedBytes)
        assertTrue(!d.isReached("20270102"))
        assertTrue(d.add(1000L, "20270102"))
        assertTrue(d.isReached("20270102"))
    }

    @Test fun dailyLimitOffNeverReached() {
        val d = DailyCounter()
        assertTrue(!d.add(5L * 1024 * 1024 * 1024, "20270101"))
        assertTrue(!d.isReached("20270101"))
        assertEquals(5L * 1024 * 1024 * 1024, d.usedBytes) // still counted
    }

    @Test fun limitOptionsLabels() {
        assertEquals("Off", LimitOptions.speedLabel(0L))
        assertEquals("100 KB/s", LimitOptions.speedLabel(100L * 1024))
        assertEquals("2 MB/s", LimitOptions.speedLabel(2L * 1024 * 1024))
        assertEquals("Off", LimitOptions.dailyLabel(0L))
        assertEquals("100 MB", LimitOptions.dailyLabel(100L * 1024 * 1024))
        assertEquals("2 GB", LimitOptions.dailyLabel(2L * 1024 * 1024 * 1024))
        assertEquals(LimitOptions.speedBps.size, LimitOptions.speedLabels.size)
        assertEquals(LimitOptions.dailyBytes.size, LimitOptions.dailyLabels.size)
    }

    @Test fun segmentCountAdaptiveUpTo8() {
        val mib = 1024L * 1024
        // Direct HTTP: up to 8, small files fewer.
        assertEquals(1, RangePlanner.segmentCount(500 * 1024, 8))
        assertEquals(2, RangePlanner.segmentCount(2 * mib, 8))
        assertEquals(4, RangePlanner.segmentCount(4 * mib, 8))
        assertEquals(8, RangePlanner.segmentCount(64 * mib, 8))
        assertEquals(8, RangePlanner.segmentCount(2L * 1024 * mib, 8))
        // Extractor streams keep proven 4.
        assertEquals(4, RangePlanner.segmentCount(64 * mib, 4))
        // No-range / unknown length: single stream.
        assertEquals(1, RangePlanner.segmentCount(64 * mib, 8, ranges = false))
        assertEquals(1, RangePlanner.segmentCount(0, 8))
    }

    @Test fun workStealingSplitsSlowestRange() {
        val mib = 1024L * 1024
        val ranges = RangePlanner.initial(16 * mib, 4)
        // Claim all 4; three finish, one crawls at 1 MiB done.
        val claimed = (0 until 4).map { RangePlanner.claimOrSteal(ranges)!! }
        claimed[0].pos = claimed[0].end
        claimed[1].pos = claimed[1].end
        claimed[2].pos = claimed[2].end
        claimed[3].pos = claimed[3].start + mib // 3 MiB left
        for (r in claimed) r.claimed = r === claimed[3]
        val stolen = RangePlanner.claimOrSteal(ranges)!!
        // Victim keeps [start, pos+1.5MiB), thief [split,end).
        assertEquals(claimed[3].start + mib + 3 * mib / 2, stolen.start)
        assertEquals(stolen.start, claimed[3].end)
        assertEquals(16 * mib, stolen.end)
        assertTrue(RangePlanner.validate(ranges, 16 * mib))
        // No byte lost or double-counted by the split.
        assertEquals(13 * mib, RangePlanner.downloaded(ranges))
        // Remainder now 1.5 MiB each: too small to steal again.
        assertEquals(null, RangePlanner.claimOrSteal(ranges))
        // Finish both: complete, exact total.
        claimed[3].pos = claimed[3].end; stolen.pos = stolen.end
        assertTrue(RangePlanner.isComplete(ranges))
        assertEquals(16 * mib, RangePlanner.downloaded(ranges))
    }

    @Test fun stealFromMigratedV16Partial() {
        val mib = 1024L * 1024
        // V1.6 partial: 4 equal segments of 8 MiB file, half done each.
        val ranges = RangePlanner.migrate(8 * mib, 4,
            longArrayOf(mib, mib, mib, mib))!!
        assertEquals(4 * mib, RangePlanner.downloaded(ranges))
        // 8 workers: 4 claim, next 4 steal (1 MiB remains each
        // segment = below 2xMIN_STEAL, so no steal: owners finish).
        val first = (0 until 4).map { RangePlanner.claimOrSteal(ranges)!! }
        assertEquals(4, first.size)
        assertEquals(null, RangePlanner.claimOrSteal(ranges))
        // Bigger file: 64 MiB, V1.6 4 segments, idle workers steal.
        val big = RangePlanner.migrate(64 * mib, 4,
            longArrayOf(0, 0, 0, 0))!!
        val workers = (0 until 8).map { RangePlanner.claimOrSteal(big)!! }
        assertEquals(8, workers.size)
        assertEquals(8, big.size)
        assertTrue(RangePlanner.validate(big, 64 * mib))
        assertEquals(0L, RangePlanner.downloaded(big))
    }

    @Test fun migrateRejectsUntrustworthyState() {
        val mib = 1024L * 1024
        // Segment done beyond its size, wrong count, bad total.
        assertEquals(null, RangePlanner.migrate(8 * mib, 4,
            longArrayOf(3 * mib, 0, 0, 0)))
        assertEquals(null, RangePlanner.migrate(8 * mib, 4,
            longArrayOf(0, 0)))
        assertEquals(null, RangePlanner.migrate(0, 4,
            longArrayOf(0, 0, 0, 0)))
        assertEquals(null, RangePlanner.migrate(8 * mib, 0, LongArray(0)))
        // Encode/decode round-trip + corruption refused.
        val ranges = RangePlanner.initial(10 * mib, 8)
        ranges[0].pos = ranges[0].end
        val flat = RangePlanner.encode(ranges)
        val back = RangePlanner.decode(flat, 10 * mib)!!
        assertEquals(RangePlanner.downloaded(ranges),
            RangePlanner.downloaded(back))
        flat[4] += 1 // gap/overlap in coverage
        assertEquals(null, RangePlanner.decode(flat, 10 * mib))
        assertEquals(null, RangePlanner.decode(longArrayOf(0, 5), 10 * mib))
    }

    @Test fun speedLimiterSharedAcross8Segments() {
        // 8 workers x 64 KiB at 100 KB/s: ONE schedule, waits
        // 0,640,...,4480 ms — aggregate cap, not 8x.
        val r = RateLimiter { 0L }
        r.limitBps = 100L * 1024
        val waits = (0 until 8).map { r.reserve(64L * 1024) }
        assertEquals(listOf(0L, 640L, 1280L, 1920L, 2560L, 3200L, 3840L, 4480L),
            waits)
    }
}
