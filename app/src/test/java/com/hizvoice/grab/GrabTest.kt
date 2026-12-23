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

    @Test fun pageLinkDetection() {
        assertTrue(LinkExtractor.isPageLink("https://www.tiktok.com/@x/video/123"))
        assertTrue(LinkExtractor.isPageLink("https://youtu.be/abc12345678"))
    }
}
