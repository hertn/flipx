package app.selfiemirror

import android.net.Network
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Fujifilm Wi-Fi remote (the protocol Camera Remote / XApp use): PTP containers over TCP.
 * Command socket 55740, event socket 55741, live view socket 55742.
 * Steps follow libfuji (github.com/petabyt/libfuji), the "wireless communication" remote path.
 */
class Fuji(private val net: Network, private val log: (String) -> Unit) {
    companion object {
        const val HOST = "192.168.0.1"
        const val OK = 0x2001
        private const val SESSION_ALREADY_OPEN = 0x201E
        fun hex(v: Int) = "0x" + Integer.toHexString(v)
    }

    class Reply(val code: Int, val data: ByteArray)

    private val sockets = mutableListOf<Socket>()
    private lateinit var inp: DataInputStream
    private lateinit var out: OutputStream
    private lateinit var video: Socket
    private lateinit var eventSock: Socket
    private var tid = 1
    private var openCaptureTid = 0
    private lateinit var cmdSock: Socket
    /** Called with (property, value) whenever the camera reports a setting changed, also from its own dials. */
    @Volatile var onProp: ((Int, Int) -> Unit)? = null
    @Volatile var closed = false; private set
    /** Camera state (0xDF00): 0 = waiting for OK on the camera, 6 = remote access. */
    @Volatile var state = -1; private set

    private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    private fun open(port: Int, timeoutMs: Int): Socket {
        val s = net.socketFactory.createSocket()
        synchronized(sockets) { sockets += s }
        s.connect(InetSocketAddress(HOST, port), 5000)
        s.soTimeout = timeoutMs
        s.tcpNoDelay = true
        return s
    }

    /** The camera opens these ports a moment after InitiateOpenCapture; Fujifilm's app retries too. */
    private fun retryOpen(port: Int): Socket {
        repeat(20) { runCatching { return open(port, 0) }; Thread.sleep(250) }
        return open(port, 0)
    }

    /** One length-prefixed packet from the command socket, without its 4-byte length. */
    private fun readPacket(): ByteBuffer {
        val len = Integer.reverseBytes(inp.readInt())
        require(len in 4..(64 shl 20)) { "bad packet length $len" }
        return le(ByteArray(len - 4).also { inp.readFully(it) })
    }

    private fun container(type: Int, code: Int, t: Int, payload: ByteArray): ByteArray =
        le(12 + payload.size).putInt(12 + payload.size).putShort(type.toShort())
            .putShort(code.toShort()).putInt(t).put(payload).array()

    /** PTP transaction: command, optional data phase out, then data in (if any) + response. */
    @Synchronized
    fun call(code: Int, vararg params: Int, data: ByteArray? = null): Reply {
        val t = tid++
        val p = le(params.size * 4).also { b -> params.forEach { b.putInt(it) } }
        out.write(container(1, code, t, p.array()))
        if (data != null) out.write(container(2, code, t, data))
        out.flush()
        var got = ByteArray(0)
        while (true) {
            val r = readPacket()
            val type = r.short.toInt() and 0xffff
            val c = r.short.toInt() and 0xffff
            r.int // transaction id
            val rest = ByteArray(r.remaining()).also { r.get(it) }
            when (type) {
                2 -> got = rest
                3 -> return Reply(c, got)
            }
        }
    }

    fun getInt(prop: Int): Int {
        val r = call(0x1015, prop)
        if (r.code != OK || r.data.size < 2) return -1
        return if (r.data.size >= 4) le(r.data).int else le(r.data).short.toInt() and 0xffff
    }

    private fun set16(prop: Int, v: Int) = call(0x1016, prop, data = le(2).putShort(v.toShort()).array())
    private fun set32(prop: Int, v: Int) = call(0x1016, prop, data = le(4).putInt(v).array())

    /** Reads the camera's changed-properties list (0xD212); keeps [state] current. */
    /**
     * The camera's status list (0xD212): the settings it is really using. GetDevicePropValue/Desc only echo the last
     * value the phone set (they said f/1.0 on an f/2.8 lens) and miss changes made by the step commands.
     */
    fun events(dump: Boolean = false): Map<Int, Int> {
        val r = call(0x1015, 0xD212)
        val map = HashMap<Int, Int>()
        if (r.code != OK || r.data.size < 2) return map
        val b = le(r.data)
        val seen = StringBuilder()
        repeat(b.short.toInt() and 0xffff) {
            if (b.remaining() < 6) return map
            val code = b.short.toInt() and 0xffff
            val v = b.int
            map[code] = v
            if (dump) seen.append(" ${Integer.toHexString(code)}=${Integer.toHexString(v)}")
            if (code == 0xDF00 && v != state) { log("camera state $v"); state = v }
            onProp?.invoke(code, v)
        }
        if (dump) log("camera reports:$seen")
        return map
    }

    /** Connects and starts live view. [onWaitForOk] fires if the camera asks the user to accept. */
    fun connect(name: String, onWaitForOk: () -> Unit, onStep: (String) -> Unit) {
        val cmd = open(55740, 180_000).also { cmdSock = it } // long: the camera holds replies while its Allow box is up
        inp = DataInputStream(BufferedInputStream(cmd.getInputStream()))
        out = BufferedOutputStream(cmd.getOutputStream())

        // Fuji's own init packet (not standard PTP/IP): length, type 1, version, client GUID, UTF-16 name
        val init = le(82).putInt(82).putInt(1).putInt(0x8f53e4f2.toInt())
            .putInt(0x5d48a5ad).putInt(0x0b7fb287).putInt(0xd0ded5d3.toInt()).putInt(0)
        name.take(26).forEach { init.putChar(it) }
        out.write(init.array()); out.flush()
        val ackType = readPacket().int
        if (ackType != 2) error("camera refused the connection (reply type $ackType)")
        log("camera said hello")

        Thread.sleep(100) // Fuji needs >= 50 ms before OpenSession
        tid = 1 // Fuji starts OpenSession at transaction 1
        val s = call(0x1002, 1)
        if (s.code != OK && s.code != SESSION_ALREADY_OPEN) error("open session failed ${hex(s.code)}")

        events()
        if (state <= 0) {
            log("waiting for OK on the camera")
            onWaitForOk()
            val until = System.currentTimeMillis() + 90_000
            while (state <= 0 && !closed) {
                if (System.currentTimeMillis() > until) error("nobody pressed OK on the camera")
                Thread.sleep(200); events()
            }
        }

        // Camera Remote's order (openFuji, from Fujifilm's app): function mode = remote, exchange the remote
        // version, then live view. XApp's newer steps (libfuji, version >= 0x20007) hang on the X-T3.
        onStep("Starting live view…")
        cmd.soTimeout = 15_000 // from here a silent camera means a wrong step, not a person deciding
        log("set remote mode: ${hex(set16(0xDF01, 5).code)}")
        log("camera remote version ${hex(getInt(0xDF24))}")
        log("set remote version: ${hex(set32(0xDF24, 0x2000C).code)}")
        openCaptureTid = tid
        val oc = call(0x101C, 0, 0) // InitiateOpenCapture: camera opens the event + video sockets
        log("open capture: ${hex(oc.code)}")
        if (oc.code != OK) error("camera would not start remote mode ${hex(oc.code)}")
        eventSock = retryOpen(55741)
        video = retryOpen(55742)
        log("live view sockets open")
    }

    /** True while the camera is in its gallery mode: no live view frames then. */
    @Volatile var browsing = false; private set

    /**
     * Leaves live view for the camera's remote gallery, where the card's photos can be read (handle 1 = newest).
     * Order found by testing on the X-T3: TerminateOpenCapture, close the live view sockets (the camera answers
     * nothing until they're gone), camera state 0xDF00 = 6, function mode 11, get-object version 0xDF25 = 5.
     * Function mode 2 (Camera Remote's viewer) makes the X-T3 drop its Wi-Fi. Returns the number of photos.
     */
    /** Waits after each mode switch, polling D212 meanwhile; tested 3x on the X-T3 (12 s originally, then 5, 2.5). */
    var gallerySwitchMs = 1_000L
    var liveSwitchMs = 2_500L

    @Synchronized fun openGallery(): Int {
        browsing = true
        events()
        log("gallery: end live view ${hex(call(0x1018, openCaptureTid).code)}")
        // keep the live view sockets open (libfuji does); the camera resumes them on the next InitiateOpenCapture
        Thread.sleep(1000); events() // without this pause the camera never answers the next command
        log("gallery: remote access ${hex(set16(0xDF00, 6).code)}")
        var n = events()[0xD222]
        events()
        log("gallery: image view mode ${hex(set16(0xDF01, 11).code)}")
        // The X-T3 reads its card after this and silently drops any command sent in the next few seconds
        // (seen: one sent at +0.1 s lost for good, one at +15 s answered at once). So send nothing for a while.
        watchSwitch(gallerySwitchMs)
        cmdSock.soTimeout = 25_000
        try { log("gallery: version ${hex(set32(0xDF25, 5).code)}") } finally { cmdSock.soTimeout = 15_000 }
        log("gallery: real file sizes ${hex(set16(0xD227, 1).code)}") // else the camera cuts every file at 167936 bytes
        n = events()[0xD222] ?: n ?: getInt(0xD222)
        log("gallery: $n photos")
        return n
    }

    /** Back from the gallery to live view (libfuji fuji_config_liveview); the caller restarts the frame and event readers. */
    @Synchronized fun closeGallery() {
        set16(0xD227, 0)
        log("live: remote access ${hex(set16(0xDF00, 6).code)}")
        events()
        log("live: remote mode ${hex(set16(0xDF01, 5).code)}")
        watchSwitch(liveSwitchMs) // same as entering the gallery: commands right after a mode switch get dropped
        cmdSock.soTimeout = 25_000
        try { log("live: remote version ${hex(set32(0xDF24, 0x2000C).code)}") } finally { cmdSock.soTimeout = 15_000 }
        events()
        openCaptureTid = tid
        val oc = call(0x101C, 0, 0)
        log("live: open capture ${hex(oc.code)}")
        if (oc.code != OK) error("camera would not restart live view ${hex(oc.code)}")
        browsing = false
    }

    /**
     * The 12 s a mode switch needs: after DF01 changes, the X-T3 drops the next property access (DF25 / DF24) if it
     * comes too early, and that session is dead. shortcut: fixed wait, found by testing; shorten once a ready signal is known.
     */
    private fun watchSwitch(ms: Long = 12_000) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < ms) {
            events() // answered throughout but stays empty, so it can't tell when the camera is ready
            Thread.sleep(500)
        }
    }

    /** PTP ObjectInfo fields we use. */
    class ObjInfo(val format: Int, val size: Int, val name: String)

    fun objectInfo(handle: Int): ObjInfo? {
        val r = call(0x1008, handle)
        if (r.code != OK || r.data.size < 53) { log("object info $handle: ${hex(r.code)}"); return null }
        val b = le(r.data)
        b.int // storage
        val format = b.short.toInt() and 0xffff
        b.short // protection
        val size = b.int
        val name = runCatching { // name is only used for the cache file; don't fail the photo over it
            b.position(52)
            val len = b.get().toInt() and 0xff
            String(CharArray((len - 1).coerceIn(0, b.remaining() / 2)) { b.char })
        }.getOrDefault("photo$handle")
        return ObjInfo(format, size, name)
    }

    fun thumbnail(handle: Int): ByteArray? = call(0x100A, handle).let { if (it.code == OK && it.data.size > 100) it.data else null }

    /**
     * The whole file, 1 MB at a time like libfuji. ObjectInfo's size is wrong here (it said 167936 for a bigger
     * JPEG), so read until the camera sends a short chunk.
     */
    fun download(handle: Int): ByteArray {
        val all = java.io.ByteArrayOutputStream(1 shl 20)
        while (true) {
            val r = call(0x101B, handle, all.size(), 0x100000)
            if (r.code != OK) { if (all.size() > 0) break else error("download failed: ${hex(r.code)}") }
            all.write(r.data)
            if (r.data.size < 0x100000) break
        }
        log("downloaded $handle: ${all.size()} bytes")
        return all.toByteArray()
    }

    /** Blocks, delivering each live view JPEG until closed. */
    fun frames(onFrame: (ByteArray) -> Unit) {
        val vi = DataInputStream(BufferedInputStream(video.getInputStream(), 1 shl 16))
        val head = ByteArray(18)
        while (!closed) {
            vi.readFully(head)
            val len = le(head).int // includes the 18-byte header
            if (traceFrames > 0) { traceFrames--; log("frame header ${head.joinToString(" ") { "%02x".format(it) }} len $len") }
            require(len in 18..(16 shl 20)) { "bad live view frame length $len" }
            onFrame(ByteArray(len - 18).also { vi.readFully(it) })
        }
    }

    /** The camera pushes notices on the event socket; read and drop them so it never stalls. */
    fun drainEvents() {
        val ins = DataInputStream(BufferedInputStream(eventSock.getInputStream()))
        while (!closed) {
            val len = Integer.reverseBytes(ins.readInt())
            if (len !in 12..65536) { log("odd event packet length $len; ignoring the event channel"); break }
            val b = le(ByteArray(len - 4).also { ins.readFully(it) })
            val type = b.short.toInt() and 0xffff
            val code = b.short.toInt() and 0xffff
            b.int // transaction id
            val params = generateSequence { if (b.remaining() >= 4) b.int else null }.toList()
            log("camera event type $type ${hex(code)} ${params.joinToString(",") { hex(it) }}")
            if (shooting) shotEvents.offer(code)
        }
        val rest = ByteArray(4096) // keep reading so the camera never blocks on this socket
        while (!closed && eventSock.getInputStream().read(rest) >= 0) Unit
    }

    /** True while a shot is in progress: Fujifilm's app pauses its polling until the camera reports the shot done. */
    @Volatile var shooting = false; private set
    private val shotEvents = java.util.concurrent.LinkedBlockingQueue<Int>()

    /** Logs the next few live view frame headers (debugging what happens after a shot). */
    @Volatile var traceFrames = 0

    var onPostview: ((ByteArray) -> Unit)? = null

    fun shutter(): Int {
        // As XApp does (libFFIR CCommandOpenCapture::RunCommand): polling paused, one InitiateCapture(0, 0),
        // then wait for the camera's own "capture complete" event before anything else is sent
        traceFrames = 6
        shotEvents.clear()
        shooting = true
        try {
            val r = call(0x100E, 0, 0)
            log("capture: ${hex(r.code)}")
            val until = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < until) {
                val ev = shotEvents.poll(until - System.currentTimeMillis(), java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                if (ev == 0xC001) { // Fuji PreviewAvailable: XApp then fetches the postview (0x9022, param 0) and the camera carries on
                    val p = call(0x9022, 0)
                    log("postview fetched: ${hex(p.code)}, ${p.data.size} bytes")
                    if (p.code == OK && p.data.isNotEmpty()) onPostview?.invoke(p.data) // remote mode refuses card access, so this is all we get
                    break
                }
            }
            return r.code
        } finally { shooting = false }
    }

    /** A property's type, current value and allowed values (PTP GetDevicePropDesc). */
    class Desc(val type: Int, val current: Int, val values: List<Int>, val max: Int)

    fun desc(prop: Int): Desc? {
        val r = call(0x1014, prop)
        if (r.code != OK) { log("can't read ${hex(prop)}: ${hex(r.code)}"); return null }
        log("desc ${hex(prop)}: ${r.data.joinToString(" ") { "%02x".format(it) }}")
        return runCatching { parseDesc(r.data) }.getOrElse {
            log("odd reply for ${hex(prop)}: $it ${r.data.joinToString(" ") { "%02x".format(it) }}"); null
        }
    }

    private fun parseDesc(data: ByteArray): Desc {
        val b = le(data)
        val prop = b.short.toInt() and 0xffff
        val type = b.short.toInt() and 0xffff; b.get()
        fun v(): Int = when (type) {
            1 -> b.get().toInt(); 2 -> b.get().toInt() and 0xff
            3 -> b.short.toInt(); 4 -> b.short.toInt() and 0xffff
            5, 6 -> b.int
            else -> error("property ${hex(prop)} has type $type")
        }
        v(); val cur = v()
        if (!b.hasRemaining()) return Desc(type, cur, emptyList(), 0)
        return when (b.get().toInt()) {
            1 -> { v(); Desc(type, cur, emptyList(), v()) } // range: min, max (step unused)
            2 -> Desc(type, cur, List(b.short.toInt() and 0xffff) { v() }, 0)
            else -> Desc(type, cur, emptyList(), 0)
        }
    }

    fun setValue(prop: Int, type: Int, v: Int): Int = when (type) {
        1, 2 -> call(0x1016, prop, data = byteArrayOf(v.toByte()))
        3, 4 -> set16(prop, v)
        else -> set32(prop, v)
    }.code

    /** XApp's step buttons for shutter (0x902C), aperture (0x902D), exposure comp (0x902E): 1 = up, 0 = down. */
    fun step(op: Int, up: Boolean) = call(op, if (up) 1 else 0).code

    /** XApp's touch AF: half-press locked on one cell of the camera's focus grid. */
    fun focus(param: Int) = call(0x9026, param).code
    fun unfocus() = call(0x9027).code

    fun close() {
        if (closed) return
        // Tell the camera we're leaving (openFuji's order), so it is usable again right away. Short timeout: it may be gone.
        runCatching {
            if (openCaptureTid != 0) {
                cmdSock.soTimeout = 2000
                log("stop live view: ${hex(call(0x1018, openCaptureTid).code)}")
                log("close session: ${hex(call(0x1003).code)}")
            }
        }.onFailure { log("goodbye failed: $it") }
        closed = true
        // Fuji's goodbye packet; ignore failures
        runCatching { if (::out.isInitialized) { out.write(byteArrayOf(8, 0, 0, 0, -1, -1, -1, -1)); out.flush() } }
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }
}
