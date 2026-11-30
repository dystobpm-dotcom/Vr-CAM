package fr.dysto.cam360

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Pilote USB expérimental pour la caméra Huawei CV60 ("HA CAM", 12D1:109B).
 *
 * Protocole : enveloppes de type "Bulk-Only" (CBW "USBC" -> données -> CSW "USBS")
 * sur deux endpoints bulk (IN 0x82 / OUT 0x03). Basé sur la lecture du crate libre
 * hacam-lib-rs ; AUCUNE garantie tant que ce n'est pas testé sur la vraie caméra.
 * Tout ce qui est envoyé / reçu est journalisé pour pouvoir corriger.
 */
class HaCam(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val log: (String) -> Unit,
) {
    companion object {
        const val VID = 0x12D1
        const val PID = 0x109B
        private const val EP_IN = 0x82
        private const val EP_OUT = 0x03
        private const val TIMEOUT_MS = 2000
        private const val MAX_RECV = 65536
        private const val CHUNK = 16384
        private const val KEEPALIVE_RECV = 64

        /** Construit un buffer de commande de 16 octets (valeurs signées du pilote d'origine). */
        private fun c(vararg v: Int): ByteArray {
            val r = ByteArray(16)
            v.forEachIndexed { i, x -> r[i] = x.toByte() }
            return r
        }

        private val OPEN_CONN = c(122, 0, 1)
        private val KEEP_ALIVE = c(122, 3, -1)
        private val GET_CAMERA_INFO = c(122, 3, 1, 0, 0, 0, 0, 0, 55, 46, 55, 50, 46, 48, 48, 0)
        private val START_LIVE = c(122, 1, 1, 0, 0, 0, 0, 0, 0, 10)
        private val GET_FRAME = c(122, 5, 1)
        private val STOP_LIVE = c(122, 1, 2)
        private val TAKE_PICTURE = c(122, 1, 5, 0, 0, 0, 0, 0, 2)
        private val CHECK_CAPTURE = c(122, 2, 5)
        private val READ_PIC_BUF = c(122, 5, 2)

        fun hex(b: ByteArray?, max: Int = 48): String {
            if (b == null) return "null"
            val n = minOf(b.size, max)
            val s = (0 until n).joinToString(" ") { "%02x".format(b[it]) }
            return "[${b.size} o] $s" + if (b.size > n) " …" else ""
        }

        private fun le32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var keepalive: ScheduledExecutorService? = null
    private val rnd = Random()

    @Volatile private var lastTx = 0L
    private var kaFailures = 0

    // ---------------------------------------------------------------- connexion

    fun open(): Boolean {
        val c = manager.openDevice(device)
        if (c == null) {
            log("openDevice a échoué (permission ?)")
            return false
        }
        val itf = device.getInterface(0)
        if (!c.claimInterface(itf, true)) {
            log("claimInterface a échoué")
            c.close()
            return false
        }
        var i: UsbEndpoint? = null
        var o: UsbEndpoint? = null
        for (k in 0 until itf.endpointCount) {
            val e = itf.getEndpoint(k)
            if (e.address == EP_IN) i = e
            if (e.address == EP_OUT) o = e
        }
        if (i == null || o == null) {
            log("Endpoints 0x82 / 0x03 introuvables")
            c.releaseInterface(itf)
            c.close()
            return false
        }
        conn = c
        iface = itf
        epIn = i
        epOut = o
        log("USB ouvert (interface 0, endpoints OK)")
        return true
    }

    /** Envoie OPEN_CONN jusqu'à 3 fois (statut 0 = ok, 1 = réessayer). */
    fun initComm(): Boolean {
        repeat(3) {
            val r = transact(OPEN_CONN)
            if (r == null || r.isEmpty()) {
                log("OPEN_CONN : pas de réponse")
                return false
            }
            when (r[0].toInt() and 0xFF) {
                0 -> {
                    log("Connexion établie avec la caméra")
                    return true
                }
                1 -> Thread.sleep(100)
                else -> {
                    log("OPEN_CONN : statut inattendu ${hex(r)}")
                    return false
                }
            }
        }
        log("OPEN_CONN : 3 tentatives sans succès")
        return false
    }

    fun startKeepalive() {
        keepalive = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ keepaliveIfIdle() }, 500, 250, TimeUnit.MILLISECONDS)
        }
    }

    private fun keepaliveIfIdle() {
        if (System.currentTimeMillis() - lastTx < 450) return
        val r = transact(KEEP_ALIVE, KEEPALIVE_RECV)
        if (r == null || r.isEmpty() || r[0].toInt() != 0) {
            if (kaFailures++ < 5) log("keepalive : ${hex(r)}")
        }
    }

    fun close() {
        keepalive?.shutdownNow()
        try {
            iface?.let { conn?.releaseInterface(it) }
        } catch (_: Exception) {
        }
        conn?.close()
        conn = null
    }

    // ---------------------------------------------------------------- commandes

    fun cameraInfo(): ByteArray? = transact(GET_CAMERA_INFO)

    fun startLiveView(): Boolean {
        val r = transact(START_LIVE)
        log("START_LIVE_VIEW -> ${hex(r)}")
        return r != null
    }

    fun stopLiveView() {
        val r = transact(STOP_LIVE)
        log("STOP_LIVE_VIEW -> ${hex(r)}")
    }

    /** Reçoit une image complète du live (assemblée à partir de fragments). */
    fun liveFrame(): ByteArray? {
        val out = ByteArrayOutputStream()
        repeat(200) {
            val r = transact(GET_FRAME) ?: return null
            if (r.size < 32) {
                log("Fragment trop court : ${hex(r)}")
                return null
            }
            val len = le32(r, 28)
            if (len < 0 || 32 + len > r.size) {
                log("Longueur de fragment invalide ($len) : ${hex(r, 40)}")
                return null
            }
            out.write(r, 32, len)
            if (r[1].toInt() == 1) return out.toByteArray()
        }
        log("Image live jamais terminée (200 fragments)")
        return null
    }

    /** Déclenche une photo puis récupère l'image. Orientation : 0, 90, 180 ou 270. */
    fun takePicture(orientation: Int = 0): ByteArray? {
        val cmd = TAKE_PICTURE.copyOf()
        cmd[8] = orientation.toByte()
        log("TAKE_PICTURE -> ${hex(transact(cmd))}")

        var ready = false
        for (n in 0 until 60) {
            Thread.sleep(250)
            val s = transact(CHECK_CAPTURE) ?: return null
            val st = if (s.isEmpty()) -1 else s[0].toInt() and 0xFF
            if (n < 5 || st != 1) log("CHECK_CAPTURE statut $st : ${hex(s, 24)}")
            if (st == 0 || st == 3) {
                ready = true
                break
            }
        }
        if (!ready) {
            log("La caméra n'a pas confirmé la prise de vue")
            return null
        }

        val out = ByteArrayOutputStream()
        var received = 0
        repeat(5000) {
            val cmd2 = READ_PIC_BUF.copyOf()
            for (k in 0 until 4) cmd2[8 + k] = ((received ushr (8 * k)) and 0xFF).toByte()
            val r = transact(cmd2) ?: return null
            if (r.size < 20) {
                log("READ_PIC_BUF trop court : ${hex(r)}")
                return null
            }
            val len = le32(r, 16)
            if (len < 0 || 20 + len > r.size) {
                log("READ_PIC_BUF longueur invalide ($len) : ${hex(r, 40)}")
                return null
            }
            out.write(r, 20, len)
            received += len
            if (r[1].toInt() == 1) {
                log("Photo reçue : $received octets")
                return out.toByteArray()
            }
        }
        return null
    }

    // ---------------------------------------------------------------- transport

    private fun header(cmd: ByteArray, tag: Int, maxRecv: Int): ByteArray {
        val h = ByteArray(31)
        "USBC".toByteArray(Charsets.US_ASCII).copyInto(h, 0)
        h[4] = (tag ushr 24).toByte()          // check_int, big-endian
        h[5] = (tag ushr 16).toByte()
        h[6] = (tag ushr 8).toByte()
        h[7] = tag.toByte()
        h[8] = maxRecv.toByte()                // taille max de réception, little-endian
        h[9] = (maxRecv ushr 8).toByte()
        h[10] = (maxRecv ushr 16).toByte()
        h[11] = (maxRecv ushr 24).toByte()
        h[12] = 0x80.toByte()                  // lecture (toutes les commandes utilisées ici)
        h[13] = 0
        h[14] = 16
        cmd.copyInto(h, 15, 0, minOf(cmd.size, 16))
        return h
    }

    private fun isCsw(all: ByteArray, tag: Int): Boolean {
        val n = all.size
        if (n < 13) return false
        if (all[n - 13] != 'U'.code.toByte() || all[n - 12] != 'S'.code.toByte() ||
            all[n - 11] != 'B'.code.toByte() || all[n - 10] != 'S'.code.toByte()
        ) return false
        return all[n - 9] == (tag ushr 24).toByte() && all[n - 8] == (tag ushr 16).toByte() &&
            all[n - 7] == (tag ushr 8).toByte() && all[n - 6] == tag.toByte()
    }

    /** Envoie une commande et lit la réponse jusqu'à l'enveloppe "USBS". */
    @Synchronized
    private fun transact(cmd: ByteArray, maxRecv: Int = MAX_RECV): ByteArray? {
        val c = conn ?: return null
        val out = epOut ?: return null
        val inp = epIn ?: return null
        val tag = rnd.nextInt()
        val h = header(cmd, tag, maxRecv)
        lastTx = System.currentTimeMillis()

        val sent = c.bulkTransfer(out, h, h.size, TIMEOUT_MS)
        if (sent != h.size) {
            log("Envoi échoué ($sent / ${h.size})")
            return null
        }

        val buf = ByteArray(CHUNK)
        val acc = ByteArrayOutputStream()
        var total = 0
        var empty = 0
        while (total < maxRecv + 13 + CHUNK) {
            val n = c.bulkTransfer(inp, buf, buf.size, TIMEOUT_MS)
            if (n < 0) {
                if (acc.size() == 0) {
                    log("Lecture : délai dépassé / erreur")
                    return null
                }
                log("Lecture interrompue sans enveloppe USBS : ${hex(acc.toByteArray())}")
                return acc.toByteArray()
            }
            if (n == 0) {
                if (++empty > 5) break
                continue
            }
            acc.write(buf, 0, n)
            total += n
            val all = acc.toByteArray()
            if (isCsw(all, tag)) {
                lastTx = System.currentTimeMillis()
                return all.copyOf(all.size - 13)
            }
        }
        log("Enveloppe USBS jamais reçue (${acc.size()} octets lus)")
        return acc.toByteArray()
    }
}
