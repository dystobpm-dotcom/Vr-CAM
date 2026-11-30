package fr.dysto.cam360

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder

/** Micro du téléphone -> AAC-LC 44,1 kHz mono -> RTMP (silence si le micro est indisponible). */
class AudioStreamer(private val pub: RtmpPublisher, private val log: (String) -> Unit) {
    @Volatile private var run = false
    private var th: Thread? = null

    fun start() {
        run = true
        th = Thread { loop() }.apply { isDaemon = true; start() }
    }

    fun stop() {
        run = false
        try { th?.join(1500) } catch (_: Exception) {}
        th = null
    }

    private fun loop() {
        val rate = 44100
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        try {
            try {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 16384))
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    r.startRecording()
                    rec = r
                } else {
                    r.release()
                }
            } catch (e: Exception) {
                log("Audio : micro indisponible (${e.message})")
            }
            log(if (rec != null) "Audio : micro actif" else "Audio : silence (pas de micro)")
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 96000)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codec = c
            pub.audioConfig()
            val buf = ByteArray(2048)
            val info = MediaCodec.BufferInfo()
            var totalSamples = 0L
            val t0 = System.nanoTime()
            while (run) {
                var n: Int
                if (rec != null) {
                    n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                } else {
                    java.util.Arrays.fill(buf, 0)
                    n = buf.size
                    val due = t0 + totalSamples * 1_000_000_000L / rate
                    val wait = (due - System.nanoTime()) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                }
                val i = c.dequeueInputBuffer(10000)
                if (i >= 0) {
                    val ib = c.getInputBuffer(i)!!
                    ib.clear()
                    ib.put(buf, 0, n)
                    c.queueInputBuffer(i, 0, n, totalSamples * 1_000_000L / rate, 0)
                    totalSamples += n / 2
                }
                while (true) {
                    val o = c.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val ob = c.getOutputBuffer(o)!!
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val d = ByteArray(info.size)
                        ob.get(d)
                        pub.audio(d, info.presentationTimeUs)
                    }
                    c.releaseOutputBuffer(o, false)
                }
            }
        } catch (e: Exception) {
            log("Audio : erreur (${e.javaClass.simpleName} : ${e.message})")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
        }
    }
}
