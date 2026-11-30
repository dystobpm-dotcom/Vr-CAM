package fr.dysto.cam360

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.SSLSocketFactory

/** Client RTMP minimal : publie un flux H.264 (vidéo seule) vers un serveur d'ingestion (Restream, YouTube…). */
class RtmpPublisher(private val log: (String) -> Unit) {

    private class Msg(val type: Int, val ts: Int, val sid: Int, val data: ByteArray)
    private class Pkt(val ts: Int, val data: ByteArray, val type: Int = 9)
    private class Cs {
        var ts = 0
        var len = 0
        var type = 0
        var sid = 0
        var ext = false
        var got = 0
        var buf: ByteArrayOutputStream? = null
    }
    private class P(val d: ByteArray) {
        var p = 0
    }

    private var sock: Socket? = null
    private var inp: DataInputStream? = null
    private var out: OutputStream? = null
    private val wLock = Any()
    private val css = HashMap<Int, Cs>()
    private var outChunk = 128
    private var inChunk = 128
    private var streamId = 1
    private var bytesIn = 0L
    private var lastAck = 0L
    private var ackWindow = 2_500_000L

    @Volatile private var open = false
    @Volatile private var waitKey = true
    private val queue = LinkedBlockingQueue<Pkt>()
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var configSent = false
    private var basePts = -1L
    @Volatile private var vSent = 0
    @Volatile private var aSent = 0
    @Volatile private var bSent = 0L
    private var lastStat = 0L
    private val clock0 = System.nanoTime()
    private var vOff = -1L
    private var aOff = -1L
    private var aBase = -1L
    @Volatile private var lastVTs = 0
    @Volatile private var lastATs = 0
    @Volatile private var gen = 0
    @Volatile private var closing = false
    @Volatile private var reconnecting = false
    @Volatile private var shift = 0L
    private var lastUrl = ""
    private var lastKey = ""

    // ------------------------------------------------------------------ lecture

    private fun rd(): Int {
        val b = inp!!.read()
        if (b < 0) throw java.io.EOFException("flux fermé")
        bytesIn++
        return b
    }

    private fun rdFull(n: Int): ByteArray {
        val b = ByteArray(n)
        inp!!.readFully(b)
        bytesIn += n
        return b
    }

    private fun rd24(): Int {
        val a = rd()
        val b = rd()
        val c = rd()
        return (a shl 16) or (b shl 8) or c
    }

    private fun rd32(): Int {
        val a = rd()
        val b = rd()
        val c = rd()
        val d = rd()
        return (a shl 24) or (b shl 16) or (c shl 8) or d
    }

    private fun readMessage(): Msg {
        while (true) {
            val b0 = rd()
            val fmt = b0 ushr 6
            var csid = b0 and 63
            if (csid == 0) {
                csid = rd() + 64
            } else if (csid == 1) {
                val a = rd()
                val b = rd()
                csid = a + b * 256 + 64
            }
            val cs = css.getOrPut(csid) { Cs() }
            if (fmt <= 2) {
                var ts = rd24()
                if (fmt <= 1) {
                    cs.len = rd24()
                    cs.type = rd()
                }
                if (fmt == 0) {
                    val a = rd()
                    val b = rd()
                    val c = rd()
                    val d = rd()
                    cs.sid = a or (b shl 8) or (c shl 16) or (d shl 24)
                }
                cs.ext = ts == 0xFFFFFF
                if (cs.ext) ts = rd32()
                cs.ts = if (fmt == 0) ts else cs.ts + ts
                cs.buf = ByteArrayOutputStream()
                cs.got = 0
            } else {
                if (cs.ext) rd32()
                if (cs.buf == null) {
                    cs.buf = ByteArrayOutputStream()
                    cs.got = 0
                }
            }
            val n = minOf(inChunk, cs.len - cs.got)
            if (n > 0) {
                cs.buf!!.write(rdFull(n))
                cs.got += n
            }
            if (cs.got >= cs.len) {
                val m = Msg(cs.type, cs.ts, cs.sid, cs.buf!!.toByteArray())
                cs.buf = null
                return m
            }
        }
    }

    private fun be32(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 255) shl 24) or ((d[o + 1].toInt() and 255) shl 16) or
            ((d[o + 2].toInt() and 255) shl 8) or (d[o + 3].toInt() and 255)

    /** Messages de contrôle du serveur (taille de morceau, fenêtre d'acquittement, ping). */
    private fun control(m: Msg) {
        when (m.type) {
            20 -> if (open) log("RTMP serveur : " + parseCmd(m.data).toString().take(300))
            1 -> if (m.data.size >= 4) inChunk = be32(m.data, 0) and 0x7FFFFFFF
            5 -> if (m.data.size >= 4) ackWindow = (be32(m.data, 0).toLong() and 0xFFFFFFFFL).coerceAtLeast(1)
            4 -> if (m.data.size >= 6 && m.data[1].toInt() == 6) {
                val r = ByteArray(6)
                r[1] = 7
                m.data.copyInto(r, 2, 2, 6)
                sendMsg(2, 4, 0, 0, r)
            }
        }
        if (bytesIn - lastAck >= ackWindow) {
            lastAck = bytesIn
            val a = ByteArray(4)
            a[0] = (bytesIn ushr 24).toByte()
            a[1] = (bytesIn ushr 16).toByte()
            a[2] = (bytesIn ushr 8).toByte()
            a[3] = bytesIn.toByte()
            sendMsg(2, 3, 0, 0, a)
        }
    }

    // ------------------------------------------------------------------ écriture

    private fun put32(o: ByteArrayOutputStream, v: Int) {
        o.write(v ushr 24)
        o.write(v ushr 16)
        o.write(v ushr 8)
        o.write(v)
    }

    private fun sendMsg(csid: Int, type: Int, ts: Int, sid: Int, data: ByteArray) {
        synchronized(wLock) {
            val o = out ?: return
            val bo = ByteArrayOutputStream(data.size + 64)
            val ext = ts >= 0xFFFFFF
            val t = if (ext) 0xFFFFFF else ts
            bo.write(csid and 63)
            bo.write(t ushr 16)
            bo.write(t ushr 8)
            bo.write(t)
            bo.write(data.size ushr 16)
            bo.write(data.size ushr 8)
            bo.write(data.size)
            bo.write(type)
            bo.write(sid)
            bo.write(sid ushr 8)
            bo.write(sid ushr 16)
            bo.write(sid ushr 24)
            if (ext) put32(bo, ts)
            var off = 0
            while (true) {
                val n = minOf(outChunk, data.size - off)
                if (n > 0) bo.write(data, off, n)
                off += n
                if (off >= data.size) break
                bo.write(0xC0 or (csid and 63))
                if (ext) put32(bo, ts)
            }
            o.write(bo.toByteArray())
            o.flush()
        }
    }

    // ------------------------------------------------------------------ AMF0

    private fun amfStr(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.write(2)
        o.write(b.size ushr 8)
        o.write(b.size)
        o.write(b, 0, b.size)
    }

    private fun amfKey(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.write(b.size ushr 8)
        o.write(b.size)
        o.write(b, 0, b.size)
    }

    private fun amfNum(o: ByteArrayOutputStream, d: Double) {
        o.write(0)
        val l = java.lang.Double.doubleToLongBits(d)
        for (i in 7 downTo 0) o.write((l ushr (8 * i)).toInt())
    }

    private fun amfEnd(o: ByteArrayOutputStream) {
        o.write(0)
        o.write(0)
        o.write(9)
    }

    private fun u16(s: P): Int {
        val v = ((s.d[s.p].toInt() and 255) shl 8) or (s.d[s.p + 1].toInt() and 255)
        s.p += 2
        return v
    }

    private fun skipObj(s: P) {
        while (true) {
            val n = u16(s)
            if (n == 0) {
                s.p++
                return
            }
            s.p += n
            amfValue(s)
        }
    }

    private fun amfValue(s: P): Any? {
        val m = s.d[s.p++].toInt() and 255
        return when (m) {
            0 -> {
                var l = 0L
                for (i in 0 until 8) l = (l shl 8) or (s.d[s.p++].toLong() and 255)
                java.lang.Double.longBitsToDouble(l)
            }
            1 -> s.d[s.p++].toInt() != 0
            2 -> {
                val n = u16(s)
                val str = String(s.d, s.p, n, Charsets.UTF_8)
                s.p += n
                str
            }
            3 -> {
                skipObj(s)
                Unit
            }
            8 -> {
                s.p += 4
                skipObj(s)
                Unit
            }
            5, 6 -> null
            else -> throw IllegalStateException("AMF $m")
        }
    }

    private fun parseCmd(d: ByteArray): List<Any?> {
        val res = ArrayList<Any?>()
        val s = P(d)
        try {
            while (s.p < d.size) res.add(amfValue(s))
        } catch (_: Exception) {
        }
        return res
    }

    /** Attend la réponse (_result / _error) à la commande de numéro [txn]. */
    private fun awaitResult(txn: Int, what: String): List<Any?>? {
        repeat(60) {
            val m = readMessage()
            control(m)
            if (m.type == 20) {
                val c = parseCmd(m.data)
                val name = c.getOrNull(0) as? String
                if ((name == "_result" || name == "_error") && (c.getOrNull(1) as? Double)?.toInt() == txn) {
                    if (name == "_error") {
                        log("RTMP $what refusé")
                        return null
                    }
                    return c
                }
            }
        }
        log("RTMP $what : pas de réponse")
        return null
    }

    private fun command(csid: Int, sid: Int, build: (ByteArrayOutputStream) -> Unit) {
        val o = ByteArrayOutputStream()
        build(o)
        sendMsg(csid, 20, 0, sid, o.toByteArray())
    }

    // ------------------------------------------------------------------ connexion

    /** Se connecte (3 essais) et lance la publication. [url] : rtmp://hôte/app (sans la clé), [key] : clé de stream. */
    fun connect(url: String, key: String): Boolean {
        lastUrl = url
        lastKey = key
        closing = false
        for (i in 1..3) {
            if (connectOnce(url, key)) return true
            if (closing || i == 3) break
            try { Thread.sleep(2500) } catch (_: Exception) {}
        }
        return false
    }

    private fun connectOnce(url: String, key: String): Boolean {
        css.clear()
        outChunk = 128
        inChunk = 128
        bytesIn = 0L
        lastAck = 0L
        ackWindow = 2_500_000L
        try {
            val u = url.trim().trimEnd('/')
            val m = Regex("^(rtmps?)://([^/:]+)(?::(\\d+))?/(.+)$").matchEntire(u)
            if (m == null) {
                log("URL RTMP invalide (attendu : rtmp://hôte/app)")
                return false
            }
            val tls = m.groupValues[1] == "rtmps"
            val host = m.groupValues[2]
            val port = m.groupValues[3].ifEmpty { if (tls) "443" else "1935" }.toInt()
            val app = m.groupValues[4]
            log("RTMP : connexion à $host:$port…")

            val s: Socket = if (tls) SSLSocketFactory.getDefault().createSocket() else Socket()
            s.connect(InetSocketAddress(host, port), 8000)
            s.tcpNoDelay = true
            s.soTimeout = 10000
            sock = s
            inp = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
            out = s.getOutputStream()

            // poignée de main
            val c1 = ByteArray(1537)
            c1[0] = 3
            val rnd = ByteArray(1528)
            Random().nextBytes(rnd)
            rnd.copyInto(c1, 9)
            out!!.write(c1)
            out!!.flush()
            rdFull(1)
            val s1 = rdFull(1536)
            rdFull(1536)
            out!!.write(s1)
            out!!.flush()

            // morceaux de 4096 octets
            val cs = ByteArray(4)
            cs[2] = 0x10
            sendMsg(2, 1, 0, 0, cs)
            outChunk = 4096

            command(3, 0) {
                amfStr(it, "connect")
                amfNum(it, 1.0)
                it.write(3)
                amfKey(it, "app")
                amfStr(it, app)
                amfKey(it, "type")
                amfStr(it, "nonprivate")
                amfKey(it, "flashVer")
                amfStr(it, "FMLE/3.0 (compatible; FMSc/1.0)")
                amfKey(it, "tcUrl")
                amfStr(it, u)
                amfEnd(it)
            }
            if (awaitResult(1, "connect") == null) return fail()

            command(3, 0) {
                amfStr(it, "releaseStream")
                amfNum(it, 2.0)
                it.write(5)
                amfStr(it, key)
            }
            command(3, 0) {
                amfStr(it, "FCPublish")
                amfNum(it, 3.0)
                it.write(5)
                amfStr(it, key)
            }
            command(3, 0) {
                amfStr(it, "createStream")
                amfNum(it, 4.0)
                it.write(5)
            }
            val r = awaitResult(4, "createStream") ?: return fail()
            streamId = (r.getOrNull(3) as? Double)?.toInt() ?: 1

            command(4, streamId) {
                amfStr(it, "publish")
                amfNum(it, 0.0)
                it.write(5)
                amfStr(it, key)
                amfStr(it, "live")
            }
            var started = false
            repeat(60) {
                if (started) return@repeat
                val msg = readMessage()
                control(msg)
                if (msg.type == 20) {
                    val txt = String(msg.data, Charsets.ISO_8859_1)
                    if (txt.contains("onStatus")) {
                        if (txt.contains("NetStream.Publish.Start")) {
                            started = true
                        } else if (txt.contains("Failed") || txt.contains("BadName") || txt.contains("Rejected") ||
                            txt.contains("Denied") || txt.contains("Unauthorized") || txt.contains("error")
                        ) {
                            log("RTMP : publication refusée (clé ou URL incorrecte ?)")
                            return fail()
                        }
                    }
                }
            }
            if (!started) {
                log("RTMP : le serveur n'a pas confirmé la publication")
                return fail()
            }

            // métadonnées
            val md = ByteArrayOutputStream()
            amfStr(md, "@setDataFrame")
            amfStr(md, "onMetaData")
            md.write(8)
            put32(md, 4)
            amfKey(md, "width")
            amfNum(md, 1280.0)
            amfKey(md, "height")
            amfNum(md, 640.0)
            amfKey(md, "videocodecid")
            amfNum(md, 7.0)
            amfKey(md, "framerate")
            amfNum(md, 30.0)
            amfEnd(md)
            sendMsg(4, 18, 0, streamId, md.toByteArray())

            s.soTimeout = 0
            open = true
            startThreads()
            log("RTMP : publication démarrée")
            return true
        } catch (e: Exception) {
            log("RTMP : échec de connexion (${e.javaClass.simpleName} : ${e.message})")
            return fail()
        }
    }

    private fun fail(): Boolean {
        hardClose(false)
        return false
    }

    private fun onLost() {
        if (closing || reconnecting) return
        reconnecting = true
        Thread {
            try {
                open = false
                gen++
                try { sock?.close() } catch (_: Exception) {}
                var n = 0
                while (!closing && n < 30) {
                    n++
                    try { Thread.sleep(2000) } catch (_: Exception) {}
                    if (closing) break
                    log("RTMP : reconnexion ($n)…")
                    queue.clear()
                    if (connectOnce(lastUrl, lastKey)) {
                        shift = (System.nanoTime() - clock0) / 1_000_000
                        lastVTs = 0
                        lastATs = 0
                        waitKey = true
                        buildVideoConfig()?.let { queue.add(Pkt(0, it)) }
                        audioConfig()
                        log("RTMP : reconnecté")
                        return@Thread
                    }
                }
                if (!closing) log("RTMP : reconnexion abandonnée")
            } finally {
                reconnecting = false
            }
        }.start()
    }

    private fun startThreads() {
        gen++
        val g = gen
        // lecture : acquittements et pings du serveur
        Thread {
            try {
                while (open && gen == g) control(readMessage())
            } catch (e: Exception) {
                if (open && gen == g) {
                    log("RTMP : connexion perdue (${e.message})")
                    onLost()
                }
            }
        }.apply { isDaemon = true }.start()
        // envoi : file d'attente (ne bloque jamais l'encodeur)
        Thread {
            try {
                while (open && gen == g) {
                    val p = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (p.ts < 0) break
                    sendMsg(if (p.type == 8) 7 else 6, p.type, p.ts, streamId, p.data)
                    if (p.type == 8) aSent++ else vSent++
                    bSent += p.data.size
                    val now = System.currentTimeMillis()
                    if (now - lastStat > 3000) {
                        lastStat = now
                        log("RTMP stats : vidéo $vSent, audio $aSent, ${bSent / 1024} Ko, file ${queue.size}, ts v=$lastVTs a=$lastATs")
                    }
                }
            } catch (e: Exception) {
                if (open && gen == g) {
                    log("RTMP : envoi interrompu (${e.message})")
                    onLost()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun close() {
        closing = true
        hardClose(true)
    }

    private fun hardClose(announce: Boolean) {
        val was = open
        open = false
        gen++
        queue.clear()
        try {
            sock?.close()
        } catch (_: Exception) {
        }
        sock = null
        if (was && announce) log("RTMP : diffusion arrêtée")
    }

    // ------------------------------------------------------------------ vidéo

    private fun nals(b: ByteArray): List<ByteArray> {
        val res = ArrayList<ByteArray>()
        var i = 0
        var start = -1
        while (i + 2 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var e = i
                    while (e > start && b[e - 1].toInt() == 0) e--
                    res.add(b.copyOfRange(start, e))
                }
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start >= 0 && start < b.size) res.add(b.copyOfRange(start, b.size))
        return res
    }

    /** SPS + PPS (format Annex B) fournis par l'encodeur. */
    fun setConfig(annexB: ByteArray) {
        if (configSent) return
        for (n in nals(annexB)) {
            if (n.isEmpty()) continue
            when (n[0].toInt() and 31) {
                7 -> sps = n
                8 -> pps = n
            }
        }
        if (sps == null || pps == null) return
        val cfg = buildVideoConfig() ?: return
        configSent = true
        if (open) queue.add(Pkt(0, cfg))
    }

    private fun buildVideoConfig(): ByteArray? {
        val a = sps ?: return null
        val b = pps ?: return null
        val o = ByteArrayOutputStream()
        o.write(0x17)
        o.write(0)
        o.write(0)
        o.write(0)
        o.write(0)
        o.write(1)
        o.write(a[1].toInt())
        o.write(a[2].toInt())
        o.write(a[3].toInt())
        o.write(0xFF)
        o.write(0xE1)
        o.write(a.size ushr 8)
        o.write(a.size)
        o.write(a, 0, a.size)
        o.write(1)
        o.write(b.size ushr 8)
        o.write(b.size)
        o.write(b, 0, b.size)
        return o.toByteArray()
    }

    /** Une image encodée (Annex B). */
    fun video(annexB: ByteArray, ptsUs: Long, key: Boolean) {
        if (!open || !configSent) return
        if (queue.size > 150) {
            queue.clear()
            waitKey = true
        }
        if (waitKey) {
            if (!key) return
            waitKey = false
        }
        if (basePts < 0) {
            basePts = ptsUs
            vOff = (System.nanoTime() - clock0) / 1_000_000
        }
        val ts = (vOff + (ptsUs - basePts) / 1000 - shift).toInt().coerceAtLeast(lastVTs)
        lastVTs = ts
        val o = ByteArrayOutputStream(annexB.size + 16)
        o.write(if (key) 0x17 else 0x27)
        o.write(1)
        o.write(0)
        o.write(0)
        o.write(0)
        for (n in nals(annexB)) {
            if (n.isEmpty()) continue
            val t = n[0].toInt() and 31
            if (t == 7 || t == 8 || t == 9) continue
            put32(o, n.size)
            o.write(n, 0, n.size)
        }
        queue.add(Pkt(ts, o.toByteArray()))
    }

    // ------------------------------------------------------------------ audio AAC

    /** AudioSpecificConfig AAC-LC 44,1 kHz mono. */
    fun audioConfig() {
        if (open) queue.add(Pkt(0, byteArrayOf(0xAF.toByte(), 0, 0x12, 0x08), 8))
    }

    /** Une trame AAC brute (sans ADTS). */
    fun audio(raw: ByteArray, ptsUs: Long) {
        if (!open || !configSent) return
        if (aBase < 0) {
            aBase = ptsUs
            aOff = (System.nanoTime() - clock0) / 1_000_000
        }
        val ts = (aOff + (ptsUs - aBase) / 1000 - shift).toInt().coerceAtLeast(lastATs)
        lastATs = ts
        val o = ByteArray(raw.size + 2)
        o[0] = 0xAF.toByte()
        o[1] = 1
        System.arraycopy(raw, 0, o, 2, raw.size)
        queue.add(Pkt(ts, o, 8))
    }
}
