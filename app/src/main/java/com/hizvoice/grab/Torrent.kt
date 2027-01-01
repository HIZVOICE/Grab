package com.hizvoice.grab

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin BitTorrent engine (no libtorrent native lib: that alone
 * is ~10 MB and would break Grab's <5 MB budget; this is ~30 KB).
 * Supports: .torrent files, magnet links (BEP9 metadata exchange),
 * HTTP + UDP trackers, multi-file torrents, piece SHA-1 verify,
 * resume from verified pieces on disk, basic upload while downloading.
 * Not in V1: DHT, PEX, encryption, seeding after completion.
 * Magnet without trackers gets well-known public trackers added.
 */

// ---------- Bencode ----------
sealed class BNode(val start: Int, val end: Int)
class BInt(val v: Long, s: Int, e: Int) : BNode(s, e)
class BStr(val bytes: ByteArray, s: Int, e: Int) : BNode(s, e) {
    fun text() = String(bytes, Charsets.UTF_8)
}
class BList(val items: List<BNode>, s: Int, e: Int) : BNode(s, e)
class BDict(val map: Map<String, BNode>, s: Int, e: Int) : BNode(s, e) {
    operator fun get(k: String) = map[k]
}

object Bencode {
    fun parse(data: ByteArray): BNode = parseAt(data, 0).first
    fun parseAt(data: ByteArray, pos: Int): Pair<BNode, Int> {
        require(pos < data.size) { "Truncated torrent data" }
        return when (val c = data[pos].toInt().toChar()) {
            'i' -> {
                val end = indexOf(data, 'e'.code.toByte(), pos)
                val v = String(data, pos + 1, end - pos - 1, Charsets.US_ASCII).toLong()
                BInt(v, pos, end + 1) to end + 1
            }
            'l' -> {
                val items = mutableListOf<BNode>(); var p = pos + 1
                while (data[p].toInt().toChar() != 'e') { val (n, np) = parseAt(data, p); items += n; p = np }
                BList(items, pos, p + 1) to p + 1
            }
            'd' -> {
                val map = LinkedHashMap<String, BNode>(); var p = pos + 1
                while (data[p].toInt().toChar() != 'e') {
                    val (k, kp) = parseAt(data, p); val (v, vp) = parseAt(data, kp)
                    map[(k as BStr).text()] = v; p = vp
                }
                BDict(map, pos, p + 1) to p + 1
            }
            in '0'..'9' -> {
                val colon = indexOf(data, ':'.code.toByte(), pos)
                val len = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
                val s = colon + 1
                BStr(data.copyOfRange(s, s + len), pos, s + len) to s + len
            }
            else -> throw IllegalArgumentException("Bad bencode at $pos: $c")
        }
    }
    private fun indexOf(data: ByteArray, b: Byte, from: Int): Int {
        for (i in from until data.size) if (data[i] == b) return i
        throw IllegalArgumentException("Truncated torrent data")
    }
    fun encode(node: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        fun write(n: Any?) {
            when (n) {
                is Long, is Int -> out.write("i${n}e".toByteArray())
                is String -> { val b = n.toByteArray(); out.write("${b.size}:".toByteArray()); out.write(b) }
                is ByteArray -> { out.write("${n.size}:".toByteArray()); out.write(n) }
                is List<*> -> { out.write('l'.code); n.forEach { write(it) }; out.write('e'.code) }
                is Map<*, *> -> {
                    out.write('d'.code)
                    n.entries.sortedBy { it.key.toString() }.forEach { write(it.key.toString()); write(it.value) }
                    out.write('e'.code)
                }
                else -> throw IllegalArgumentException("Cannot bencode $n")
            }
        }
        write(node); return out.toByteArray()
    }
}

// ---------- Torrent metadata ----------
data class TorrentFile(val path: String, val length: Long, val offset: Long)
class TorrentMeta(
    val infoHash: ByteArray, val name: String, val pieceLength: Long,
    val pieceHashes: List<ByteArray>, val files: List<TorrentFile>,
    val trackers: List<String>
) {
    val totalLength: Long = files.sumOf { it.length }
    val pieceCount: Int = pieceHashes.size
    fun pieceSize(i: Int): Long =
        if (i == pieceCount - 1) totalLength - pieceLength * (pieceCount - 1) else pieceLength
}

object TorrentParse {
    val defaultTrackers = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.tracker.cl:1337/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://exodus.desync.com:6969/announce",
        "https://tracker.tamersunion.org/announce"
    )

    fun fromTorrentBytes(data: ByteArray): TorrentMeta {
        val root = Bencode.parse(data) as BDict
        val info = root["info"] as BDict
        val infoBytes = data.copyOfRange(info.start, info.end)
        val trackers = mutableListOf<String>()
        (root["announce"] as? BStr)?.text()?.let { trackers += it }
        (root["announce-list"] as? BList)?.items?.forEach { tier ->
            (tier as? BList)?.items?.forEach { (it as? BStr)?.text()?.let { u -> trackers += u } }
        }
        return fromInfo(info, sha1(infoBytes), trackers.distinct())
    }

    fun fromInfo(info: BDict, infoHash: ByteArray, trackers: List<String>): TorrentMeta {
        val name = (info["name"] as BStr).text()
        val pieceLength = (info["piece length"] as BInt).v
        val pieces = (info["pieces"] as BStr).bytes
        val hashes = (0 until pieces.size / 20).map { pieces.copyOfRange(it * 20, it * 20 + 20) }
        val files = mutableListOf<TorrentFile>()
        var offset = 0L
        val fileList = info["files"] as? BList
        if (fileList == null) {
            val len = (info["length"] as BInt).v
            files += TorrentFile(name, len, 0)
        } else {
            for (f in fileList.items) {
                val fd = f as BDict
                val len = (fd["length"] as BInt).v
                val path = (fd["path"] as BList).items.joinToString("/") { (it as BStr).text() }
                files += TorrentFile("$name/$path", len, offset); offset += len
            }
        }
        return TorrentMeta(infoHash, name, pieceLength, hashes, files, trackers)
    }

    data class Magnet(val infoHash: ByteArray, val name: String?, val trackers: List<String>)

    fun parseMagnet(uri: String): Magnet {
        require(uri.startsWith("magnet:?")) { "Not a magnet link" }
        var hash: ByteArray? = null; var name: String? = null
        val trackers = mutableListOf<String>()
        uri.removePrefix("magnet:?").split('&').forEach { part ->
            val kv = part.split('=', limit = 2); if (kv.size < 2) return@forEach
            val v = URLDecoder.decode(kv[1], "UTF-8")
            when (kv[0]) {
                "xt" -> if (v.startsWith("urn:btih:")) hash = decodeHash(v.removePrefix("urn:btih:"))
                "dn" -> name = v
                "tr" -> trackers += v
            }
        }
        val h = hash ?: throw IllegalArgumentException("Magnet link has no info hash")
        return Magnet(h, name, (trackers + defaultTrackers).distinct())
    }

    private fun decodeHash(s: String): ByteArray = when (s.length) {
        40 -> ByteArray(20) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        32 -> { // base32
            val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            val out = ByteArrayOutputStream(); var buf = 0; var bits = 0
            for (ch in s.uppercase()) {
                buf = (buf shl 5) or alpha.indexOf(ch); bits += 5
                if (bits >= 8) { bits -= 8; out.write((buf shr bits) and 0xFF) }
            }
            out.toByteArray()
        }
        else -> throw IllegalArgumentException("Bad magnet info hash")
    }

    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
    fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }
}

// ---------- Trackers ----------
object Trackers {
    fun announce(meta: TorrentMeta, peerId: ByteArray, port: Int, downloaded: Long, left: Long): List<InetSocketAddress> {
        val peers = LinkedHashSet<InetSocketAddress>()
        for (tracker in meta.trackers.take(6)) {
            runCatching {
                when {
                    tracker.startsWith("udp://") -> peers += udp(tracker, meta.infoHash, peerId, port, downloaded, left)
                    tracker.startsWith("http") -> peers += http(tracker, meta.infoHash, peerId, port, downloaded, left)
                }
            }
            if (peers.size >= 40) break
        }
        return peers.toList()
    }

    private fun http(tracker: String, hash: ByteArray, peerId: ByteArray, port: Int, downloaded: Long, left: Long): List<InetSocketAddress> {
        fun enc(b: ByteArray) = b.joinToString("") { "%%%02X".format(it) }
        val sep = if (tracker.contains('?')) "&" else "?"
        val url = tracker + sep + "info_hash=" + enc(hash) + "&peer_id=" + enc(peerId) +
            "&port=$port&uploaded=0&downloaded=$downloaded&left=$left&compact=1&event=started&numwant=50"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 15000
            setRequestProperty("User-Agent", "Grab/1.2")
        }
        val data = conn.inputStream.use { it.readBytes() }
        val root = Bencode.parse(data) as BDict
        (root["failure reason"] as? BStr)?.let { throw IllegalStateException(it.text()) }
        val out = mutableListOf<InetSocketAddress>()
        when (val p = root["peers"]) {
            is BStr -> {
                var i = 0
                while (i + 6 <= p.bytes.size) {
                    val ip = InetAddress.getByAddress(p.bytes.copyOfRange(i, i + 4))
                    val pr = ((p.bytes[i + 4].toInt() and 0xFF) shl 8) or (p.bytes[i + 5].toInt() and 0xFF)
                    if (pr > 0) out += InetSocketAddress(ip, pr)
                    i += 6
                }
            }
            is BList -> p.items.forEach { item ->
                val d = item as? BDict ?: return@forEach
                val ip = (d["ip"] as? BStr)?.text(); val pr = (d["port"] as? BInt)?.v?.toInt()
                if (ip != null && pr != null) out += InetSocketAddress(ip, pr)
            }
            else -> {}
        }
        return out
    }

    private fun udp(tracker: String, hash: ByteArray, peerId: ByteArray, port: Int, downloaded: Long, left: Long): List<InetSocketAddress> {
        val u = URL(tracker.replace("udp://", "http://"))
        val host = u.host; val tport = if (u.port > 0) u.port else 80
        DatagramSocket().use { sock ->
            sock.soTimeout = 8000
            val addr = InetAddress.getByName(host)
            val txn = (System.nanoTime() and 0x7FFFFFFF).toInt()
            // connect
            val connect = ByteBuffer.allocate(16)
                .putLong(0x41727101980L).putInt(0).putInt(txn).array()
            sock.send(DatagramPacket(connect, connect.size, addr, tport))
            val buf = ByteArray(2048)
            var pkt = DatagramPacket(buf, buf.size); sock.receive(pkt)
            var bb = ByteBuffer.wrap(buf, 0, pkt.length)
            require(bb.int == 0 && bb.int == txn) { "UDP tracker connect failed" }
            val connId = bb.long
            // announce
            val req = ByteBuffer.allocate(98)
                .putLong(connId).putInt(1).putInt(txn)
                .put(hash).put(peerId)
                .putLong(downloaded).putLong(left).putLong(0)
                .putInt(2).putInt(0).putInt((System.nanoTime() and 0x7FFFFFFF).toInt())
                .putInt(50).putShort(port.toShort()).array()
            sock.send(DatagramPacket(req, req.size, addr, tport))
            pkt = DatagramPacket(buf, buf.size); sock.receive(pkt)
            bb = ByteBuffer.wrap(buf, 0, pkt.length)
            val action = bb.int; require(action == 1 && bb.int == txn) { "UDP tracker announce failed" }
            bb.int; bb.int; bb.int // interval, leechers, seeders
            val out = mutableListOf<InetSocketAddress>()
            while (bb.remaining() >= 6) {
                val ip = ByteArray(4); bb.get(ip)
                val pr = bb.short.toInt() and 0xFFFF
                if (pr > 0) out += InetSocketAddress(InetAddress.getByAddress(ip), pr)
            }
            return out
        }
    }
}

// ---------- Peer engine ----------
class TorrentEngine(
    private val metaIn: TorrentMeta?,
    private val magnet: TorrentParse.Magnet?,
    private val stagingDir: File,
    private val paused: AtomicBoolean,
    private val cancelled: AtomicBoolean,
    // V1.6: every peer byte (piece blocks + magnet metadata)
    // counts toward the daily limit and paces against the
    // shared speed cap, same as HTTP segments.
    private val onBytes: (Long) -> Unit = {},
    private val onProgress: (downloaded: Long, total: Long, peers: Int, status: String) -> Unit
) {
    @Volatile var meta: TorrentMeta? = metaIn; private set
    private val peerId: ByteArray = ("-GR1000-" + (0 until 12).map { ('0'..'9').random() }.joinToString("")).toByteArray()
    private val downloaded = AtomicLong(0)
    @Volatile private var activePeers = 0

    fun run(): TorrentMeta {
        val m = meta ?: fetchMetadata()
        meta = m
        stagingDir.mkdirs()
        val have = BooleanArray(m.pieceCount)
        // Resume: verify pieces already on disk
        var doneBytes = 0L
        for (i in 0 until m.pieceCount) {
            if (cancelled.get()) throw InterruptedException("Cancelled")
            val data = readPiece(m, i)
            if (data != null && TorrentParse.sha1(data).contentEquals(m.pieceHashes[i])) {
                have[i] = true; doneBytes += m.pieceSize(i)
            }
        }
        downloaded.set(doneBytes)
        onProgress(doneBytes, m.totalLength, 0, if (doneBytes > 0) "Resuming" else "Finding peers")
        if (have.all { it }) return m

        val inFlight = ConcurrentHashMap.newKeySet<Int>()
        var attempts = 0
        while (!have.all { it }) {
            if (cancelled.get()) throw InterruptedException("Cancelled")
            while (paused.get() && !cancelled.get()) Thread.sleep(300)
            val peers = Trackers.announce(m, peerId, 6881, downloaded.get(), m.totalLength - downloaded.get())
            if (peers.isEmpty()) {
                attempts++
                if (attempts > 5) throw IllegalStateException("No peers found (dead torrent or tracker blocked)")
                onProgress(downloaded.get(), m.totalLength, 0, "No peers yet, retry $attempts")
                Thread.sleep(5000); continue
            }
            attempts = 0
            val pool = Executors.newFixedThreadPool(8)
            val futures = peers.take(24).map { addr ->
                pool.submit {
                    runCatching { peerSession(m, addr, have, inFlight) }
                }
            }
            futures.forEach { runCatching { it.get() } }
            pool.shutdownNow()
            if (!have.all { it } && !cancelled.get()) Thread.sleep(2000)
        }
        onProgress(m.totalLength, m.totalLength, 0, "Verifying")
        return m
    }

    private fun fetchMetadata(): TorrentMeta {
        val mag = magnet ?: throw IllegalStateException("No torrent metadata")
        onProgress(0, 0, 0, "Fetching torrent info")
        val stub = TorrentMeta(mag.infoHash, mag.name ?: "torrent", 0, emptyList(), emptyList(), mag.trackers)
        val peers = Trackers.announce(stub, peerId, 6881, 0, 0)
        if (peers.isEmpty()) throw IllegalStateException("No peers for magnet link")
        for (addr in peers.take(12)) {
            if (cancelled.get()) throw InterruptedException("Cancelled")
            val info = runCatching { metadataFromPeer(mag.infoHash, addr) }.getOrNull() ?: continue
            val dict = Bencode.parse(info) as BDict
            return TorrentParse.fromInfo(dict, mag.infoHash, mag.trackers)
        }
        throw IllegalStateException("Peers did not send torrent info")
    }

    private fun handshake(sock: Socket, hash: ByteArray, extended: Boolean): DataInputStream {
        val out = sock.getOutputStream()
        val reserved = ByteArray(8); if (extended) reserved[5] = 0x10
        out.write(19); out.write("BitTorrent protocol".toByteArray()); out.write(reserved)
        out.write(hash); out.write(peerId); out.flush()
        val input = DataInputStream(sock.getInputStream())
        val pstrlen = input.read()
        if (pstrlen != 19) throw IllegalStateException("Bad peer handshake")
        val proto = ByteArray(19); input.readFully(proto)
        val res = ByteArray(8); input.readFully(res)
        val theirHash = ByteArray(20); input.readFully(theirHash)
        val theirId = ByteArray(20); input.readFully(theirId)
        if (!theirHash.contentEquals(hash)) throw IllegalStateException("Peer hash mismatch")
        return input
    }

    private fun sendMsg(sock: Socket, id: Int, payload: ByteArray = ByteArray(0)) {
        val out = sock.getOutputStream()
        synchronized(out) {
            out.write(ByteBuffer.allocate(4).putInt(payload.size + 1).array())
            out.write(id); out.write(payload); out.flush()
        }
    }

    private fun metadataFromPeer(hash: ByteArray, addr: InetSocketAddress): ByteArray {
        Socket().use { sock ->
            sock.connect(addr, 8000); sock.soTimeout = 20000
            val input = handshake(sock, hash, extended = true)
            // extended handshake
            val ext = Bencode.encode(mapOf("m" to mapOf("ut_metadata" to 1)))
            sendMsg(sock, 20, byteArrayOf(0) + ext)
            var utId = -1; var metaSize = -1
            val pieces = HashMap<Int, ByteArray>()
            var requested = false
            while (true) {
                val len = input.readInt()
                if (len == 0) continue
                val id = input.read()
                val payload = ByteArray(len - 1); input.readFully(payload)
                onBytes(payload.size.toLong())
                if (id != 20 || payload.isEmpty()) continue
                val extId = payload[0].toInt()
                if (extId == 0) {
                    val dict = Bencode.parse(payload.copyOfRange(1, payload.size)) as BDict
                    utId = ((dict["m"] as? BDict)?.get("ut_metadata") as? BInt)?.v?.toInt() ?: -1
                    metaSize = (dict["metadata_size"] as? BInt)?.v?.toInt() ?: -1
                    if (utId < 0 || metaSize <= 0) throw IllegalStateException("Peer has no metadata")
                    val count = (metaSize + 16383) / 16384
                    for (i in 0 until count) {
                        val req = Bencode.encode(mapOf("msg_type" to 0, "piece" to i))
                        sendMsg(sock, 20, byteArrayOf(utId.toByte()) + req)
                    }
                    requested = true
                } else if (requested) {
                    val (dictNode, dictEnd) = Bencode.parseAt(payload, 1)
                    val dict = dictNode as BDict
                    val type = (dict["msg_type"] as? BInt)?.v?.toInt()
                    val piece = (dict["piece"] as? BInt)?.v?.toInt() ?: continue
                    if (type == 1) {
                        pieces[piece] = payload.copyOfRange(dictEnd, payload.size)
                        val count = (metaSize + 16383) / 16384
                        if (pieces.size == count) {
                            val info = ByteArrayOutputStream()
                            for (i in 0 until count) info.write(pieces[i]!!)
                            val bytes = info.toByteArray()
                            if (!TorrentParse.sha1(bytes).contentEquals(hash))
                                throw IllegalStateException("Metadata hash mismatch")
                            return bytes
                        }
                    } else if (type == 2) throw IllegalStateException("Peer rejected metadata request")
                }
            }
        }
    }

    private fun peerSession(m: TorrentMeta, addr: InetSocketAddress, have: BooleanArray, inFlight: MutableSet<Int>) {
        Socket().use { sock ->
            sock.connect(addr, 8000); sock.soTimeout = 45000
            val input = handshake(sock, m.infoHash, extended = false)
            synchronized(this) { activePeers++ }
            try {
                val peerHas = BooleanArray(m.pieceCount)
                var choked = true
                sendMsg(sock, 2) // interested
                // announce what we have
                val bf = ByteArray((m.pieceCount + 7) / 8)
                for (i in 0 until m.pieceCount) if (have[i]) bf[i / 8] = (bf[i / 8].toInt() or (0x80 shr (i % 8))).toByte()
                if (bf.any { it != 0.toByte() }) sendMsg(sock, 5, bf)
                var currentPiece = -1
                var pieceData: ByteArray? = null
                var blocksGot = HashSet<Int>()
                var blocksWanted = 0
                while (!cancelled.get() && !have.all { it }) {
                    while (paused.get() && !cancelled.get()) Thread.sleep(300)
                    val len = input.readInt()
                    if (len == 0) continue // keep-alive
                    val id = input.read()
                    val payload = ByteArray(len - 1); input.readFully(payload)
                    if (id == 7) onBytes(payload.size.toLong())
                    when (id) {
                        0 -> choked = true
                        1 -> {
                            choked = false
                            if (currentPiece < 0) {
                                val next = pickPiece(m, peerHas, have, inFlight)
                                if (next >= 0) {
                                    currentPiece = next; inFlight += next
                                    pieceData = ByteArray(m.pieceSize(next).toInt())
                                    blocksGot = HashSet()
                                    blocksWanted = (pieceData!!.size + 16383) / 16384
                                    requestBlocks(sock, m, next, pieceData!!.size)
                                }
                            }
                        }
                        4 -> { // have
                            val idx = ByteBuffer.wrap(payload).int
                            if (idx in 0 until m.pieceCount) peerHas[idx] = true
                        }
                        5 -> { // bitfield
                            for (i in 0 until m.pieceCount) {
                                val byte = payload.getOrElse(i / 8) { 0 }.toInt()
                                if (byte and (0x80 shr (i % 8)) != 0) peerHas[i] = true
                            }
                        }
                        6 -> { // request from peer (upload while downloading)
                            val bb = ByteBuffer.wrap(payload)
                            val idx = bb.int; val begin = bb.int; val blen = bb.int
                            if (idx in 0 until m.pieceCount && have[idx] && blen in 1..131072) {
                                val data = readPiece(m, idx)
                                if (data != null && begin + blen <= data.size) {
                                    val resp = ByteBuffer.allocate(8 + blen).putInt(idx).putInt(begin)
                                        .put(data, begin, blen).array()
                                    sendMsg(sock, 7, resp)
                                }
                            }
                        }
                        7 -> { // piece block
                            val bb = ByteBuffer.wrap(payload)
                            val idx = bb.int; val begin = bb.int
                            if (idx == currentPiece && pieceData != null) {
                                val block = payload.copyOfRange(8, payload.size)
                                System.arraycopy(block, 0, pieceData!!, begin, block.size)
                                blocksGot += begin / 16384
                                if (blocksGot.size >= blocksWanted) {
                                    if (TorrentParse.sha1(pieceData!!).contentEquals(m.pieceHashes[idx])) {
                                        writePiece(m, idx, pieceData!!)
                                        have[idx] = true
                                        downloaded.addAndGet(m.pieceSize(idx))
                                        onProgress(downloaded.get(), m.totalLength, activePeers, "Downloading")
                                    }
                                    inFlight -= idx; currentPiece = -1; pieceData = null
                                    if (!choked) {
                                        val next = pickPiece(m, peerHas, have, inFlight)
                                        if (next >= 0) {
                                            currentPiece = next; inFlight += next
                                            pieceData = ByteArray(m.pieceSize(next).toInt())
                                            blocksGot = HashSet()
                                            blocksWanted = (pieceData!!.size + 16383) / 16384
                                            requestBlocks(sock, m, next, pieceData!!.size)
                                        } else if (!have.all { it }) {
                                            // nothing this peer can give now; wait briefly then leave
                                            Thread.sleep(1500); return
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                synchronized(this) { activePeers-- }
            }
        }
    }

    private fun pickPiece(m: TorrentMeta, peerHas: BooleanArray, have: BooleanArray, inFlight: MutableSet<Int>): Int {
        // sequential-ish with random start: good for streaming order + spread
        val start = (0 until m.pieceCount).random()
        for (k in 0 until m.pieceCount) {
            val i = (start + k) % m.pieceCount
            if (!have[i] && peerHas[i] && i !in inFlight) return i
        }
        return -1
    }

    private fun requestBlocks(sock: Socket, m: TorrentMeta, piece: Int, size: Int) {
        var begin = 0
        while (begin < size) {
            val blen = minOf(16384, size - begin)
            sendMsg(sock, 6, ByteBuffer.allocate(12).putInt(piece).putInt(begin).putInt(blen).array())
            begin += blen
        }
    }

    private fun fileFor(f: TorrentFile): File {
        val safe = f.path.split('/').joinToString("/") { DownloadNaming.sanitizeTitle(it) }
        return File(stagingDir, safe)
    }

    @Synchronized
    private fun writePiece(m: TorrentMeta, index: Int, data: ByteArray) {
        var pos = index * m.pieceLength
        var written = 0
        for (f in m.files) {
            val fileEnd = f.offset + f.length
            if (fileEnd <= pos) continue
            if (f.offset >= pos + data.size) break
            val inFile = maxOf(0L, pos - f.offset)
            val count = minOf(data.size - written.toLong(), f.length - inFile).toInt()
            if (count <= 0) continue
            val file = fileFor(f); file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.length() < f.length) raf.setLength(f.length)
                raf.seek(inFile); raf.write(data, written, count)
            }
            written += count; pos += count
            if (written >= data.size) break
        }
    }

    @Synchronized
    private fun readPiece(m: TorrentMeta, index: Int): ByteArray? {
        val size = m.pieceSize(index).toInt()
        val data = ByteArray(size)
        var pos = index * m.pieceLength
        var read = 0
        for (f in m.files) {
            val fileEnd = f.offset + f.length
            if (fileEnd <= pos) continue
            if (f.offset >= pos + size) break
            val inFile = maxOf(0L, pos - f.offset)
            val count = minOf(size - read.toLong(), f.length - inFile).toInt()
            if (count <= 0) continue
            val file = fileFor(f)
            if (!file.exists() || file.length() < inFile + count) return null
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(inFile); raf.readFully(data, read, count)
            }
            read += count; pos += count
            if (read >= size) break
        }
        return if (read == size) data else null
    }

    fun stagedFiles(m: TorrentMeta): List<Pair<File, String>> =
        m.files.map { fileFor(it) to it.path }
}
