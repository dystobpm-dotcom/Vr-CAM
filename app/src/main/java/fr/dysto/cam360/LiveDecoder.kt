package fr.dysto.cam360

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer

/** Décode le flux H.264 (format Annex B, codes de départ 00 00 00 01) de la caméra vers une Surface. */
class LiveDecoder(
    private val surface: Surface,
    private val log: (String) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var ptsUs = 0L
    private var t0 = 0L
    private var dead = false
    private var formatLogged = false
    private val info = MediaCodec.BufferInfo()

    private fun nalStarts(d: ByteArray): List<Int> {
        val r = ArrayList<Int>()
        var i = 0
        while (i + 3 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if (d[i + 2].toInt() == 1) {
                    r.add(i)
                    i += 3
                    continue
                }
                if (d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1) {
                    r.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        return r
    }

    /** Cherche SPS/PPS dans l'image et démarre le décodeur. Faux tant qu'il n'y a pas de SPS. */
    private fun start(d: ByteArray): Boolean {
        val st = nalStarts(d)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for ((k, s) in st.withIndex()) {
            val e = if (k + 1 < st.size) st[k + 1] else d.size
            val hdr = if (d[s + 2].toInt() == 1) 3 else 4
            if (s + hdr >= d.size) continue
            val type = d[s + hdr].toInt() and 0x1F
            if (type == 7) sps = d.copyOfRange(s, e)
            if (type == 8) pps = d.copyOfRange(s, e)
        }
        if (sps == null) return false
        val f = MediaFormat.createVideoFormat("video/avc", 1920, 960)
        f.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        if (pps != null) f.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1_000_000)
        f.setInteger("low-latency", 1)
        val c = MediaCodec.createDecoderByType("video/avc")
        c.configure(f, surface, null, 0)
        c.start()
        codec = c
        log("Décodeur H.264 démarré (SPS ${sps.size} o, PPS ${pps?.size ?: 0} o)")
        return true
    }

    fun feed(d: ByteArray) {
        if (dead) return
        try {
            if (codec == null && !start(d)) return
            val c = codec ?: return
            val idx = c.dequeueInputBuffer(20_000)
            if (idx >= 0) {
                val b = c.getInputBuffer(idx)
                if (b != null && d.size <= b.capacity()) {
                    b.clear()
                    b.put(d)
                    val now = System.nanoTime() / 1000
                    if (t0 == 0L) t0 = now
                    ptsUs = maxOf(ptsUs + 1, now - t0)
                    c.queueInputBuffer(idx, 0, d.size, ptsUs, 0)
                } else {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                    log("Image trop grande pour le décodeur (${d.size} o)")
                }
            }
            while (true) {
                val o = c.dequeueOutputBuffer(info, 0)
                if (o >= 0) {
                    c.releaseOutputBuffer(o, true)
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!formatLogged) {
                        formatLogged = true
                        val of = c.outputFormat
                        log("Vidéo décodée : ${of.getInteger(MediaFormat.KEY_WIDTH)}x${of.getInteger(MediaFormat.KEY_HEIGHT)}")
                    }
                } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                }
            }
        } catch (e: Exception) {
            dead = true
            log("Erreur décodeur : ${e.message}")
        }
    }

    fun release() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }
}
