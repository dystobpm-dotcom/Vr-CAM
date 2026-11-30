package fr.dysto.cam360

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import java.nio.ByteBuffer

/** Enregistre le flux H.264 de la caméra tel quel dans un MP4 (sans ré-encodage). */
class Mp4Recorder(private val log: (String) -> Unit) {
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var track = -1
    private var muxStarted = false
    private var recording = false
    private var t0 = 0L
    private var lastPts = -1L
    private val info = MediaCodec.BufferInfo()

    /** Positions des codes de départ : (début, longueur du code). */
    private fun starts(d: ByteArray): List<IntArray> {
        val r = ArrayList<IntArray>()
        var i = 0
        while (i + 3 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if (d[i + 2].toInt() == 1) {
                    r.add(intArrayOf(i, 3))
                    i += 3
                    continue
                }
                if (d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1) {
                    r.add(intArrayOf(i, 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        return r
    }

    @Synchronized
    fun begin(p: ParcelFileDescriptor): Boolean {
        return try {
            pfd = p
            muxer = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            track = -1
            muxStarted = false
            lastPts = -1L
            recording = true
            log("Enregistrement armé, attente d'une image clé…")
            true
        } catch (e: Exception) {
            log("Erreur enregistrement : ${e.message}")
            false
        }
    }

    /** À appeler pour chaque image du live : apprend SPS/PPS et écrit si on enregistre. */
    @Synchronized
    fun feed(d: ByteArray) {
        val s = starts(d)
        var key = false
        for (k in s.indices) {
            val st = s[k][0]
            val hdr = st + s[k][1]
            if (hdr >= d.size) continue
            val type = d[hdr].toInt() and 0x1f
            val end = if (k + 1 < s.size) s[k + 1][0] else d.size
            when (type) {
                7 -> sps = d.copyOfRange(st, end)
                8 -> pps = d.copyOfRange(st, end)
                5 -> key = true
            }
        }
        if (!recording) return
        val m = muxer ?: return
        try {
            if (!muxStarted) {
                val a = sps
                val b = pps
                if (!key || a == null || b == null) return
                val f = MediaFormat.createVideoFormat("video/avc", 1280, 640)
                f.setByteBuffer("csd-0", ByteBuffer.wrap(a))
                f.setByteBuffer("csd-1", ByteBuffer.wrap(b))
                track = m.addTrack(f)
                m.start()
                muxStarted = true
                t0 = System.nanoTime()
                log("Enregistrement démarré")
            }
            var pts = (System.nanoTime() - t0) / 1000
            if (pts <= lastPts) pts = lastPts + 1
            lastPts = pts
            info.set(0, d.size, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            m.writeSampleData(track, ByteBuffer.wrap(d), info)
        } catch (e: Exception) {
            log("Erreur écriture MP4 : ${e.message}")
            recording = false
        }
    }

    @Synchronized
    fun end() {
        recording = false
        try {
            if (muxStarted) muxer?.stop()
        } catch (e: Exception) {
            log("Erreur fermeture MP4 : ${e.message}")
        }
        try { muxer?.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        muxer = null
        pfd = null
        muxStarted = false
    }
}
