package fr.dysto.cam360

import android.graphics.Bitmap

/**
 * Corrige la différence de couleur entre les deux objectifs d'une image équirectangulaire.
 * Les jonctions sont à 1/4 et 3/4 de la largeur ; l'objectif central occupe [0,25 ; 0,75].
 * Le gain est mesuré par tranche de hauteur (12), lissé, puis réparti des deux côtés de la jonction.
 */
object SeamFix {
    private const val N = 12

    private fun mean(b: Bitmap, u0: Float, u1: Float, v0: Float, v1: Float): FloatArray {
        val w = b.width
        val h = b.height
        val x0 = (u0 * w).toInt().coerceIn(0, w - 1)
        val x1 = (u1 * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (v0 * h).toInt().coerceIn(0, h - 1)
        val y1 = (v1 * h).toInt().coerceIn(y0 + 1, h)
        val row = IntArray(w)
        var r = 0L
        var g = 0L
        var bl = 0L
        var n = 0L
        var y = y0
        while (y < y1) {
            b.getPixels(row, 0, w, 0, y, w, 1)
            var x = x0
            while (x < x1) {
                val p = row[x]
                r += (p shr 16) and 255
                g += (p shr 8) and 255
                bl += p and 255
                n++
                x += 2
            }
            y += 2
        }
        if (n == 0L) return floatArrayOf(1f, 1f, 1f)
        return floatArrayOf(r.toFloat() / n + 1f, g.toFloat() / n + 1f, bl.toFloat() / n + 1f)
    }

    private fun smoothRows(v: Array<FloatArray>): Array<FloatArray> =
        Array(N) { j ->
            val p = maxOf(j - 1, 0)
            val q = minOf(j + 1, N - 1)
            FloatArray(3) { c -> (v[p][c] + 2f * v[j][c] + v[q][c]) / 4f }
        }

    /** Ajuste A = a*B + b : a global par canal, b par tranche. x = latéral, y = central (valeurs 0..255). */
    private fun fit(x: Array<FloatArray>, y: Array<FloatArray>, a: FloatArray): Array<FloatArray> {
        val b = Array(N) { FloatArray(3) }
        for (c in 0..2) {
            var mx = 0f
            var my = 0f
            for (j in 0 until N) { mx += x[j][c]; my += y[j][c] }
            mx /= N
            my /= N
            var cov = 0f
            var vr = 0f
            for (j in 0 until N) {
                val dx = x[j][c] - mx
                cov += dx * (y[j][c] - my)
                vr += dx * dx
            }
            cov /= N
            vr /= N
            val raw = if (vr > 1e-6f) cov / vr else 1f
            a[c] = (1f + (raw - 1f) * vr / (vr + 0.01f)).coerceIn(0.6f, 1.5f)
            for (j in 0 until N) b[j][c] = (y[j][c] - a[c] * x[j][c]).coerceIn(-0.25f, 0.25f)
        }
        return smoothRows(b)
    }

    fun apply(src: Bitmap): Bitmap {
        val bmp = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, true)
        val w = bmp.width
        val h = bmp.height
        val x1 = Array(N) { FloatArray(3) }
        val y1 = Array(N) { FloatArray(3) }
        val x2 = Array(N) { FloatArray(3) }
        val y2 = Array(N) { FloatArray(3) }
        for (j in 0 until N) {
            val v0 = (j + 0.5f) / N - 0.04f
            val v1 = (j + 0.5f) / N + 0.04f
            val ya = mean(bmp, 0.267f, 0.303f, v0, v1)
            val xa = mean(bmp, 0.197f, 0.233f, v0, v1)
            val yb = mean(bmp, 0.697f, 0.733f, v0, v1)
            val xb = mean(bmp, 0.767f, 0.803f, v0, v1)
            for (c in 0..2) {
                y1[j][c] = ya[c] / 255f; x1[j][c] = xa[c] / 255f
                y2[j][c] = yb[c] / 255f; x2[j][c] = xb[c] / 255f
            }
        }
        val a1 = FloatArray(3)
        val a2 = FloatArray(3)
        val b1 = fit(x1, y1, a1)
        val b2 = fit(x2, y2, a2)

        val tc = FloatArray(w) { -1f }
        for (x in 0 until w) {
            val u = (x + 0.5f) / w
            if (u >= 0.75f) tc[x] = (u - 0.75f) * 2f
            else if (u <= 0.25f) tc[x] = (u + 0.25f) * 2f
        }

        val row = IntArray(w)
        val c1 = FloatArray(3)
        val c2 = FloatArray(3)
        for (y in 0 until h) {
            val vf = ((y + 0.5f) / h * N - 0.5f).coerceIn(0f, (N - 1).toFloat())
            val i0 = vf.toInt().coerceAtMost(N - 2)
            val fr = vf - i0
            for (c in 0..2) {
                c1[c] = b1[i0][c] + (b1[i0 + 1][c] - b1[i0][c]) * fr
                c2[c] = b2[i0][c] + (b2[i0 + 1][c] - b2[i0][c]) * fr
            }
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val t = tc[x]
                if (t < 0f) continue
                val p = row[x]
                var out = p and 0xFF000000.toInt()
                for (c in 0..2) {
                    val shift = 16 - 8 * c
                    val v = ((p shr shift) and 255) / 255f
                    val ga = a2[c] + (a1[c] - a2[c]) * t
                    val gb = c2[c] + (c1[c] - c2[c]) * t
                    val o = ((v * ga + gb) * 255f + 0.5f).toInt().coerceIn(0, 255)
                    out = out or (o shl shift)
                }
                row[x] = out
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }
}
