// Recognise a saved panel in the live camera frame, on the device, with no model call. A port of the web
// app's align.ts. A saved map stores a small greyscale thumbnail of the panel as it looked when it was
// mapped. We compare edge images of that thumbnail and the live frame over a range of shifts and scales,
// keep the best match, then move every saved key box by that shift and scale.
package tech.tahcin.fingertip.core

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val REF_W = 160
const val REF_H = 90

/** 160x90 8-bit greyscale of a frame (stretched to that size, the same as the web app). */
fun grayFrom(frame: Bitmap, w: Int = REF_W, h: Int = REF_H): IntArray {
    val small = Bitmap.createScaledBitmap(frame, w, h, true)
    val px = IntArray(w * h)
    small.getPixels(px, 0, w, 0, 0, w, h)
    for (i in px.indices) {
        val c = px[i]
        px[i] = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
    }
    return px
}

fun encodeGray(g: IntArray): String =
    Base64.encodeToString(ByteArray(g.size) { g[it].coerceIn(0, 255).toByte() }, Base64.NO_WRAP)

fun decodeGray(b64: String): IntArray {
    val bytes = Base64.decode(b64, Base64.DEFAULT)
    return IntArray(bytes.size) { bytes[it].toInt() and 0xFF }
}

private fun edges(g: IntArray, w: Int, h: Int): FloatArray {
    val e = FloatArray(w * h)
    for (y in 1 until h - 1) for (x in 1 until w - 1) {
        val i = y * w + x
        val gx = (g[i + 1] - g[i - 1]).toFloat()
        val gy = (g[i + w] - g[i - w]).toFloat()
        e[i] = sqrt(gx * gx + gy * gy)
    }
    return e
}

private fun downsample(e: FloatArray, w: Int, h: Int): FloatArray {
    val w2 = w shr 1
    val h2 = h shr 1
    val o = FloatArray(w2 * h2)
    for (y in 0 until h2) for (x in 0 until w2) {
        val i = 2 * y * w + 2 * x
        o[y * w2 + x] = (e[i] + e[i + 1] + e[i + w] + e[i + w + 1]) / 4
    }
    return o
}

/** Normalised cross-correlation of ref (scaled by s, shifted by tx, ty in pixels) against cur. */
private fun score(ref: FloatArray, cur: FloatArray, w: Int, h: Int, s: Double, tx: Int, ty: Int, step: Int): Double {
    var sr = 0.0; var sc = 0.0; var srr = 0.0; var scc = 0.0; var src = 0.0; var n = 0
    val cx = w / 2.0
    val cy = h / 2.0
    var y = 1
    while (y < h - 1) {
        var x = 1
        while (x < w - 1) {
            val X = ((x - cx) * s + cx + tx).roundToInt()
            val Y = ((y - cy) * s + cy + ty).roundToInt()
            if (X >= 1 && Y >= 1 && X < w - 1 && Y < h - 1) {
                val a = ref[y * w + x].toDouble()
                val b = cur[Y * w + X].toDouble()
                sr += a; sc += b; srr += a * a; scc += b * b; src += a * b; n++
            }
            x += step
        }
        y += step
    }
    if (n < (w * h).toDouble() / (step * step) / 3) return -1.0
    val cov = src / n - (sr / n) * (sc / n)
    val va = srr / n - (sr / n) * (sr / n)
    val vb = scc / n - (sc / n) * (sc / n)
    return if (va > 0 && vb > 0) cov / sqrt(va * vb) else -1.0
}

/** Shift is in normalised image units. */
data class Alignment(val scale: Double, val tx: Double, val ty: Double, val confidence: Double)

fun align(refGray: IntArray, curGray: IntArray, w: Int = REF_W, h: Int = REF_H): Alignment {
    val e1 = edges(refGray, w, h)
    val e2 = edges(curGray, w, h)
    val r1 = downsample(e1, w, h)
    val r2 = downsample(e2, w, h)
    val w2 = w shr 1
    val h2 = h shr 1
    var bs = 1.0; var btx = 0; var bty = 0; var bc = -2.0
    var s = 0.8
    while (s <= 1.21) {
        for (ty in -(h2 * 0.3).roundToInt()..(h2 * 0.3).roundToInt()) {
            for (tx in -(w2 * 0.3).roundToInt()..(w2 * 0.3).roundToInt()) {
                val c = score(r1, r2, w2, h2, s, tx, ty, 2)
                if (c > bc) { bs = s; btx = tx; bty = ty; bc = c }
            }
        }
        s += 0.05
    }
    // refine at full resolution
    var fs = bs; var ftx = btx * 2; var fty = bty * 2; var fc = -2.0
    s = bs - 0.04
    while (s <= bs + 0.041) {
        for (ty in bty * 2 - 2..bty * 2 + 2) for (tx in btx * 2 - 2..btx * 2 + 2) {
            val c = score(e1, e2, w, h, s, tx, ty, 1)
            if (c > fc) { fs = s; ftx = tx; fty = ty; fc = c }
        }
        s += 0.02
    }
    return Alignment(fs, ftx.toDouble() / w, fty.toDouble() / h, max(0.0, fc))
}

/** Moves a normalised [ymin, xmin, ymax, xmax] box by an alignment. */
fun moveBox(b: FloatArray, a: Alignment): FloatArray {
    fun f(v: Float, t: Double) = min(1.0, max(0.0, (v - 0.5) * a.scale + 0.5 + t)).toFloat()
    return floatArrayOf(f(b[0], a.ty), f(b[1], a.tx), f(b[2], a.ty), f(b[3], a.tx))
}
