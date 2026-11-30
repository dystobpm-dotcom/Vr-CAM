package fr.dysto.cam360

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/** Visionneuse 360° : plaque une image équirectangulaire (2:1) à l'intérieur d'une sphère. */
class PanoView(
    ctx: Context,
    private val bitmap: Bitmap,
    private val flip: Boolean,
) : GLSurfaceView(ctx) {

    @Volatile private var yaw = 0f
    @Volatile private var pitch = 0f
    @Volatile private var fov = 80f
    private var lastX = 0f
    private var lastY = 0f

    private val scaler = ScaleGestureDetector(
        ctx,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                fov = (fov / d.scaleFactor).coerceIn(30f, 110f)
                return true
            }
        },
    )

    init {
        setEGLContextClientVersion(2)
        setRenderer(PanoRenderer())
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaler.isInProgress && e.pointerCount == 1 && height > 0) {
                    val k = fov / height
                    val s = if (flip) -1f else 1f
                    yaw -= (e.x - lastX) * k * s
                    pitch = (pitch - (e.y - lastY) * k * s).coerceIn(-90f, 90f)
                }
                lastX = e.x
                lastY = e.y
            }
        }
        return true
    }

    private inner class PanoRenderer : Renderer {
        private var prog = 0
        private var aPos = 0
        private var aUv = 0
        private var uMvp = 0
        private var tex = 0
        private var count = 0
        private lateinit var vb: FloatBuffer
        private lateinit var ib: ShortBuffer
        private val proj = FloatArray(16)
        private val view = FloatArray(16)
        private val mvp = FloatArray(16)
        private var aspect = 1f

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val stacks = 32
            val slices = 64
            val verts = FloatArray((stacks + 1) * (slices + 1) * 5)
            var p = 0
            for (i in 0..stacks) {
                val phi = Math.PI * i / stacks
                for (j in 0..slices) {
                    val th = 2.0 * Math.PI * j / slices
                    verts[p++] = (sin(phi) * sin(th)).toFloat()
                    verts[p++] = cos(phi).toFloat()
                    verts[p++] = (sin(phi) * cos(th)).toFloat()
                    verts[p++] = 1f - j.toFloat() / slices
                    verts[p++] = i.toFloat() / stacks
                }
            }
            val idx = ShortArray(stacks * slices * 6)
            var q = 0
            for (i in 0 until stacks) {
                for (j in 0 until slices) {
                    val a = i * (slices + 1) + j
                    val b = a + slices + 1
                    idx[q++] = a.toShort()
                    idx[q++] = b.toShort()
                    idx[q++] = (a + 1).toShort()
                    idx[q++] = (a + 1).toShort()
                    idx[q++] = b.toShort()
                    idx[q++] = (b + 1).toShort()
                }
            }
            count = idx.size
            vb = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            vb.put(verts).position(0)
            ib = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            ib.put(idx).position(0)

            val vs = shader(
                GLES20.GL_VERTEX_SHADER,
                "attribute vec3 aPos; attribute vec2 aUv; uniform mat4 uMvp; varying vec2 vUv;" +
                    "void main(){ gl_Position = uMvp * vec4(aPos, 1.0); vUv = aUv; }",
            )
            val fs = shader(
                GLES20.GL_FRAGMENT_SHADER,
                "precision mediump float; varying vec2 vUv; uniform sampler2D uTex;" +
                    "void main(){ gl_FragColor = texture2D(uTex, vUv); }",
            )
            prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            aPos = GLES20.glGetAttribLocation(prog, "aPos")
            aUv = GLES20.glGetAttribLocation(prog, "aUv")
            uMvp = GLES20.glGetUniformLocation(prog, "uMvp")

            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            tex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            GLES20.glViewport(0, 0, w, h)
            aspect = w.toFloat() / h.coerceAtLeast(1)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            Matrix.perspectiveM(proj, 0, fov, aspect, 0.1f, 10f)
            Matrix.setIdentityM(view, 0)
            if (flip) Matrix.rotateM(view, 0, 180f, 0f, 0f, 1f)
            Matrix.rotateM(view, 0, pitch, 1f, 0f, 0f)
            Matrix.rotateM(view, 0, yaw, 0f, 1f, 0f)
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)

            GLES20.glUseProgram(prog)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            vb.position(0)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, vb)
            GLES20.glEnableVertexAttribArray(aPos)
            vb.position(3)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 20, vb)
            GLES20.glEnableVertexAttribArray(aUv)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, count, GLES20.GL_UNSIGNED_SHORT, ib)
        }
    }
}
