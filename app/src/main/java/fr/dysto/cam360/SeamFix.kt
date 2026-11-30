package fr.dysto.cam360

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Corrige la différence de couleur entre les deux objectifs d'une image équirectangulaire.
 * Les jonctions sont à 1/4 et 3/4 de la largeur ; l'objectif central occupe [0,25 ; 0,75].
 */
object SeamFix {
    private fun mean(b: Bitmap, u0: Float, u1: Float): FloatArray {
        val w = b.width
        val h = b.height
        val x0 = (u0 * w).toInt().coerceIn(0, w - 1)
        val x1 = (u1 * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (0.35f * h).toInt()
        val y1 = (0.65f * h).toInt()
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
            y += 3
        }
        if (n == 0L) return floatArrayOf(1f, 1f, 1f)
        return floatArrayOf(r.toFloat() / n, g.toFloat() / n, bl.toFloat() / n)
    }

    private fun gain(a: FloatArray, b: FloatArray) = FloatArray(3) { (a[it] / maxOf(b[it], 1f)).coerceIn(0.6f, 1.7f) }

    private fun smooth(x: Float): Float { val t = x.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    fun apply(src: Bitmap): Bitmap {
        val bmp = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, true)
        val w = bmp.width
        val h = bmp.height
        val a1 = mean(bmp, 0.267f, 0.303f)
        val b1 = mean(bmp, 0.197f, 0.233f)
        val a2 = mean(bmp, 0.697f, 0.733f)
        val b2 = mean(bmp, 0.767f, 0.803f)
        val g1 = gain(a1, b1)
        val g2 = gain(a2, b2)
        val gr = FloatArray(w)
        val gg = FloatArray(w)
        val gb = FloatArray(w)
        for (x in 0 until w) {
            val u = (x + 0.5f) / w
            val c = FloatArray(3)
            if (u >= 0.75f || u <= 0.25f) {
                val t = if (u >= 0.75f) (u - 0.75f) * 2f else (u + 0.25f) * 2f
                for (i in 0..2) c[i] = Math.sqrt((g2[i] + (g1[i] - g2[i]) * t).toDouble()).toFloat()
            } else {
                val k1 = 1f - smooth(abs(u - 0.25f) / 0.09f)
                val k2 = 1f - smooth(abs(u - 0.75f) / 0.09f)
                for (i in 0..2) {
                    c[i] = Math.pow(1.0 / Math.sqrt(g1[i].toDouble()), k1.toDouble()).toFloat() *
                        Math.pow(1.0 / Math.sqrt(g2[i].toDouble()), k2.toDouble()).toFloat()
                }
            }
            gr[x] = c[0]; gg[x] = c[1]; gb[x] = c[2]
        }
        val row = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val r = (((p shr 16) and 255) * gr[x]).toInt().coerceIn(0, 255)
                val g = (((p shr 8) and 255) * gg[x]).toInt().coerceIn(0, 255)
                val b = ((p and 255) * gb[x]).toInt().coerceIn(0, 255)
                row[x] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }
}
