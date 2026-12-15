package fr.dysto.cam360

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reçoit la vidéo décodée (inputSurface), corrige la couleur entre les deux objectifs,
 * l'affiche sur `out` et, si demandé, l'encode en H.264 vers un MP4.
 */
class GlPipeline(private val out: SurfaceTexture, private val log: (String) -> Unit) {
    private val W = 1280
    private val H = 640
    private val thread = HandlerThread("gl").also { it.start() }
    private val h = Handler(thread.looper)

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var winSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var oesTex = 0
    private var inST: SurfaceTexture? = null
    @Volatile var inputSurface: Surface? = null
    @Volatile private var released = false

    private val tm = FloatArray(16)
    private var progMain = 0
    private var progEst = 0
    private var fbo = 0
    private var estTex = 0
    private var progView = 0
    private var flatFbo = 0
    private var flatTex = 0
    @Volatile private var lookOn = false
    @Volatile private var lookYaw = 0f
    @Volatile private var lookPitch = 0f
    @Volatile private var lookFov = 75f
    private val ga1 = floatArrayOf(1f, 1f, 1f)
    private val ga2 = floatArrayOf(1f, 1f, 1f)
    private val gb1 = FloatArray(36)
    private val gb2 = FloatArray(36)
    private var gainsInit = false
    private var frameNo = 0
    private val estBuf = ByteBuffer.allocateDirect(192).order(ByteOrder.nativeOrder())
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().also {
        it.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        it.position(0)
    }

    private var enc: MediaCodec? = null
    private var encInput: Surface? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var track = -1
    private var muxStarted = false
    @Volatile private var recording = false
    private val info = MediaCodec.BufferInfo()

    private val vs = "attribute vec4 aPos;\nvarying vec2 vUv;\n" +
        "void main(){ gl_Position = aPos; vUv = aPos.xy * 0.5 + 0.5; }\n"

    private val fsMain = "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vUv;\n" +
        "uniform samplerExternalOES uTex;\n" +
        "uniform mat4 uTm;\n" +
        "uniform vec3 uA1;\n" +
        "uniform vec3 uA2;\n" +
        "uniform vec3 uB1[12];\n" +
        "uniform vec3 uB2[12];\n" +
        "void main(){\n" +
        "  vec3 c = texture2D(uTex, (uTm * vec4(vUv, 0.0, 1.0)).xy).rgb;\n" +
        "  float u = vUv.x;\n" +
        "  if (u > 0.25 && u < 0.75) { gl_FragColor = vec4(c, 1.0); return; }\n" +
        "  float vf = clamp(vUv.y * 12.0 - 0.5, 0.0, 11.0);\n" +
        "  vec3 b1 = vec3(0.0);\n" +
        "  vec3 b2 = vec3(0.0);\n" +
        "  for (int i = 0; i < 12; i++) {\n" +
        "    float w = max(0.0, 1.0 - abs(vf - float(i)));\n" +
        "    b1 += uB1[i] * w;\n" +
        "    b2 += uB2[i] * w;\n" +
        "  }\n" +
        "  float t = u >= 0.75 ? (u - 0.75) * 2.0 : (u + 0.25) * 2.0;\n" +
        "  vec3 ga = mix(uA2, uA1, t);\n" +
        "  vec3 gb = mix(b2, b1, t);\n" +
        "  gl_FragColor = vec4(clamp(c * ga + gb, 0.0, 1.0), 1.0);\n" +
        "}\n"

    /** Vue 360° : on regarde à l'intérieur de la sphère, dans la direction (lacet, tangage) avec un champ vertical donné. */
    private val fsView = "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
        "precision highp float;\n" +
        "#else\n" +
        "precision mediump float;\n" +
        "#endif\n" +
        "varying vec2 vUv;\n" +
        "uniform sampler2D uFlat;\n" +
        "uniform float uYaw;\n" +
        "uniform float uPitch;\n" +
        "uniform float uTanH;\n" +
        "uniform float uAspect;\n" +
        "void main(){\n" +
        "  vec2 p = (vUv - 0.5) * 2.0 * uTanH;\n" +
        "  vec3 d = vec3(p.x * uAspect, p.y, 1.0);\n" +
        "  float cp = cos(uPitch); float sp = sin(uPitch);\n" +
        "  d = vec3(d.x, d.y * cp + d.z * sp, -d.y * sp + d.z * cp);\n" +
        "  float cy = cos(uYaw); float sy = sin(uYaw);\n" +
        "  d = vec3(d.x * cy + d.z * sy, d.y, -d.x * sy + d.z * cy);\n" +
        "  float lon = atan(d.x, d.z);\n" +
        "  float lat = atan(d.y, length(d.xz));\n" +
        "  vec2 uv = vec2(lon / 6.2831853 + 0.5, lat / 3.1415927 + 0.5);\n" +
        "  gl_FragColor = vec4(texture2D(uFlat, uv).rgb, 1.0);\n" +
        "}\n"

    private val fsEst = "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vUv;\n" +
        "uniform samplerExternalOES uTex;\n" +
        "uniform mat4 uTm;\n" +
        "void main(){\n" +
        "  float i = floor(gl_FragCoord.x);\n" +
        "  float j = floor(gl_FragCoord.y);\n" +
        "  float vc = (j + 0.5) / 12.0;\n" +
        "  float seam = i < 2.0 ? 0.25 : 0.75;\n" +
        "  float side = mod(i, 2.0) < 0.5 ? -1.0 : 1.0;\n" +
        "  float uc = seam + side * 0.035;\n" +
        "  vec3 s = vec3(0.0);\n" +
        "  for (int a = 0; a < 6; a++) {\n" +
        "    for (int b = 0; b < 6; b++) {\n" +
        "      vec2 uv = vec2(uc + (float(a) - 2.5) * 0.006, vc + (float(b) - 2.5) * 0.012);\n" +
        "      s += texture2D(uTex, (uTm * vec4(uv, 0.0, 1.0)).xy).rgb;\n" +
        "    }\n" +
        "  }\n" +
        "  gl_FragColor = vec4(s / 36.0, 1.0);\n" +
        "}\n"

    init {
        val latch = CountDownLatch(1)
        h.post {
            try {
                initGl()
            } catch (e: Exception) {
                log("Erreur OpenGL : ${e.message}")
                inputSurface = null
            }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("shader : " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun program(f: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, f))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("programme : " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(dpy, v, 0, v, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_NONE,
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attribs, 0, cfgs, 0, 1, n, 0)
        cfg = cfgs[0] ?: throw RuntimeException("pas de configuration EGL")
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        winSurf = EGL14.eglCreateWindowSurface(dpy, cfg, out, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, winSurf, winSurf, ctx)

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        progMain = program(fsMain)
        progEst = program(fsEst)
        progView = program(fsView)

        GLES20.glGenTextures(1, t, 0)
        flatTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flatTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, W, H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glGenFramebuffers(1, t, 0)
        flatFbo = t[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, flatFbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, flatTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        GLES20.glGenTextures(1, t, 0)
        estTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, estTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 12, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glGenFramebuffers(1, t, 0)
        fbo = t[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, estTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        val st = SurfaceTexture(oesTex)
        st.setDefaultBufferSize(W, H)
        st.setOnFrameAvailableListener({ h.post { draw() } }, h)
        inST = st
        inputSurface = Surface(st)
    }

    /** Active la vue 360° de l'aperçu (lacet/tangage en degrés, champ vertical en degrés). N'affecte pas l'enregistrement. */
    fun setLookAround(on: Boolean, yaw: Float, pitch: Float, fov: Float) {
        lookYaw = yaw
        lookPitch = pitch
        lookFov = fov
        lookOn = on
    }

    private fun drawView(sw: Int, sh: Int) {
        val p = progView
        GLES20.glUseProgram(p)
        val pos = GLES20.glGetAttribLocation(p, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flatTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uFlat"), 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uYaw"), Math.toRadians(lookYaw.toDouble()).toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uPitch"), Math.toRadians(lookPitch.toDouble()).toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uTanH"), Math.tan(Math.toRadians(lookFov / 2.0)).toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uAspect"), sw.toFloat() / sh.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
    }

    private fun drawQuad(prog: Int) {
        GLES20.glUseProgram(prog)
        val pos = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTm"), 1, false, tm, 0)
        if (prog == progMain) {
            GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uA1"), ga1[0], ga1[1], ga1[2])
            GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "uA2"), ga2[0], ga2[1], ga2[2])
            GLES20.glUniform3fv(GLES20.glGetUniformLocation(prog, "uB1"), 12, gb1, 0)
            GLES20.glUniform3fv(GLES20.glGetUniformLocation(prog, "uB2"), 12, gb2, 0)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
    }

    private val na1 = FloatArray(3)
    private val na2 = FloatArray(3)
    private val nb1 = FloatArray(36)
    private val nb2 = FloatArray(36)

    private fun smoothRows(v: FloatArray) {
        val o = v.copyOf()
        for (j in 0 until 12) {
            val p = maxOf(j - 1, 0)
            val q = minOf(j + 1, 11)
            for (c in 0..2) v[j * 3 + c] = (o[p * 3 + c] + 2f * o[j * 3 + c] + o[q * 3 + c]) / 4f
        }
    }

    /** Ajuste A = a*B + b (a global, b par tranche) pour un joint ; x = objectif latéral, y = objectif central. */
    private fun fit(x: FloatArray, y: FloatArray, outA: FloatArray, outB: FloatArray) {
        for (c in 0..2) {
            var mx = 0f
            var my = 0f
            for (j in 0 until 12) { mx += x[j * 3 + c]; my += y[j * 3 + c] }
            mx /= 12f
            my /= 12f
            var cov = 0f
            var vr = 0f
            for (j in 0 until 12) {
                val dx = x[j * 3 + c] - mx
                cov += dx * (y[j * 3 + c] - my)
                vr += dx * dx
            }
            vr /= 12f
            cov /= 12f
            val raw = if (vr > 1e-6f) cov / vr else 1f
            val a = (1f + (raw - 1f) * vr / (vr + 0.01f)).coerceIn(0.6f, 1.5f)
            outA[c] = a
            for (j in 0 until 12) outB[j * 3 + c] = (y[j * 3 + c] - a * x[j * 3 + c]).coerceIn(-0.25f, 0.25f)
        }
        smoothRows(outB)
    }

    private val x1 = FloatArray(36)
    private val y1 = FloatArray(36)
    private val x2 = FloatArray(36)
    private val y2 = FloatArray(36)

    private fun estimate() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, 4, 12)
        drawQuad(progEst)
        estBuf.clear()
        GLES20.glReadPixels(0, 0, 4, 12, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, estBuf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        fun px(i: Int, j: Int, c: Int) = (estBuf.get((j * 4 + i) * 4 + c).toInt() and 255) / 255f
        for (j in 0 until 12) for (c in 0..2) {
            x1[j * 3 + c] = px(0, j, c)   // objectif latéral, joint 1/4
            y1[j * 3 + c] = px(1, j, c)   // objectif central, joint 1/4
            y2[j * 3 + c] = px(2, j, c)   // objectif central, joint 3/4
            x2[j * 3 + c] = px(3, j, c)   // objectif latéral, joint 3/4
        }
        fit(x1, y1, na1, nb1)
        fit(x2, y2, na2, nb2)
        val k = if (gainsInit) 0.15f else 1f
        for (c in 0..2) {
            ga1[c] += (na1[c] - ga1[c]) * k
            ga2[c] += (na2[c] - ga2[c]) * k
        }
        for (i in 0 until 36) {
            gb1[i] += (nb1[i] - gb1[i]) * k
            gb2[i] += (nb2[i] - gb2[i]) * k
        }
        gainsInit = true
    }

    private fun draw() {
        val st = inST
        if (released || st == null) return
        try {
            EGL14.eglMakeCurrent(dpy, winSurf, winSurf, ctx)
            st.updateTexImage()
            st.getTransformMatrix(tm)
            if (frameNo++ % 3 == 0) estimate()
            val sz = IntArray(1)
            EGL14.eglQuerySurface(dpy, winSurf, EGL14.EGL_WIDTH, sz, 0)
            val sw = sz[0]
            EGL14.eglQuerySurface(dpy, winSurf, EGL14.EGL_HEIGHT, sz, 0)
            val sh = sz[0]
            if (lookOn) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, flatFbo)
                GLES20.glViewport(0, 0, W, H)
                drawQuad(progMain)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, sw, sh)
                drawView(sw, sh)
            } else {
                GLES20.glViewport(0, 0, sw, sh)
                drawQuad(progMain)
            }
            EGL14.eglSwapBuffers(dpy, winSurf)
            if (recording && encSurf != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(dpy, encSurf, encSurf, ctx)
                GLES20.glViewport(0, 0, W, H)
                drawQuad(progMain)
                EGLExt.eglPresentationTimeANDROID(dpy, encSurf, st.timestamp)
                EGL14.eglSwapBuffers(dpy, encSurf)
                drain(0)
                EGL14.eglMakeCurrent(dpy, winSurf, winSurf, ctx)
            }
        } catch (e: Exception) {
            log("Erreur rendu : ${e.message}")
        }
    }

    /** Vide l'encodeur vers le MP4. Retourne vrai à la fin du flux. */
    private fun drain(timeoutUs: Long): Boolean {
        val e = enc ?: return true
        while (true) {
            val i = e.dequeueOutputBuffer(info, timeoutUs)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val m = muxer
                if (m != null) {
                    track = m.addTrack(e.outputFormat)
                    m.start()
                    muxStarted = true
                }
            } else if (i >= 0) {
                val buf = e.getOutputBuffer(i)
                val isCfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (isCfg) info.size = 0
                if (buf != null && info.size > 0 && muxStarted) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer?.writeSampleData(track, buf, info)
                }
                e.releaseOutputBuffer(i, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
            }
        }
    }

    /** Démarre l'enregistrement MP4 (corrigé). Bloque brièvement ; faux en cas d'échec. */
    fun startRecording(p: ParcelFileDescriptor): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        h.post {
            try {
                val f = MediaFormat.createVideoFormat("video/avc", W, H)
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                f.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
                f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                val e = MediaCodec.createEncoderByType("video/avc")
                e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val s = e.createInputSurface()
                e.start()
                enc = e
                encInput = s
                encSurf = EGL14.eglCreateWindowSurface(dpy, cfg, s, intArrayOf(EGL14.EGL_NONE), 0)
                muxer = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                pfd = p
                track = -1
                muxStarted = false
                recording = true
                ok = true
            } catch (e: Exception) {
                log("Erreur démarrage enregistrement : ${e.message}")
                closeRecording()
                try { p.close() } catch (_: Exception) {}
            }
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return ok
    }

    private fun closeRecording() {
        recording = false
        try { enc?.stop() } catch (_: Exception) {}
        try { enc?.release() } catch (_: Exception) {}
        try { if (muxStarted) muxer?.stop() } catch (e: Exception) { log("Erreur fermeture MP4 : ${e.message}") }
        try { muxer?.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        if (encSurf != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, winSurf, winSurf, ctx)
            EGL14.eglDestroySurface(dpy, encSurf)
            encSurf = EGL14.EGL_NO_SURFACE
        }
        try { encInput?.release() } catch (_: Exception) {}
        enc = null
        encInput = null
        muxer = null
        pfd = null
        muxStarted = false
    }

    private fun finishRecording() {
        if (enc == null) return
        recording = false
        try {
            enc?.signalEndOfInputStream()
            var n = 0
            while (n < 60 && !drain(20_000)) n++
        } catch (e: Exception) {
            log("Erreur fin d'enregistrement : ${e.message}")
        }
        closeRecording()
    }

    fun stopRecording() {
        val latch = CountDownLatch(1)
        h.post {
            finishRecording()
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
    }

    fun release() {
        val latch = CountDownLatch(1)
        h.post {
            released = true
            try {
                finishRecording()
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (winSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, winSurf)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                inputSurface?.release()
                inST?.release()
                EGL14.eglTerminate(dpy)
            } catch (e: Exception) {
                log("Erreur libération OpenGL : ${e.message}")
            }
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        thread.quitSafely()
    }
}
