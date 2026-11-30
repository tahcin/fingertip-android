// On-device index fingertip tracker built on MediaPipe Hand Landmarker. The model ships in the APK's
// assets, so tracking works with no network.
package tech.tahcin.fingertip.core

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

class FingerReading(
    /** Smoothed pointer position with the tip offset applied, normalised 0..1. Use this for hit testing. */
    val x: Float,
    val y: Float,
    /** Index finger extended while middle, ring and pinky are curled. */
    val pointing: Boolean,
    val confidence: Float,
    /** All 21 landmarks as x0,y0,x1,y1,... normalised. */
    val landmarks: FloatArray,
    val detectMs: Long,
)

private class LowPass {
    var last: Float? = null
        private set

    fun filter(x: Float, alpha: Float): Float {
        val y = last?.let { alpha * x + (1 - alpha) * it } ?: x
        last = y
        return y
    }

    fun reset() {
        last = null
    }
}

/** One-euro filter (Casiez et al. 2012): low jitter at rest, low lag when moving. */
private class OneEuro(var minCutoff: Float, var beta: Float, private val dCutoff: Float = 1f) {
    private val x = LowPass()
    private val dx = LowPass()
    private var lastT: Long? = null

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    fun filter(value: Float, tMs: Long): Float {
        val prev = x.last
        val lt = lastT
        if (lt == null || prev == null) {
            lastT = tMs
            dx.filter(0f, 1f)
            return x.filter(value, 1f)
        }
        val dt = maxOf(1e-3f, (tMs - lt) / 1000f)
        lastT = tMs
        val edx = dx.filter((value - prev) / dt, alpha(dCutoff, dt))
        val cutoff = minCutoff + beta * abs(edx)
        return x.filter(value, alpha(cutoff, dt))
    }

    fun reset() {
        x.reset()
        dx.reset()
        lastT = null
    }
}

class FingerTracker(
    private val context: Context,
    /** Project the pointer this many pixels beyond the fingertip, so it sits where the pad touches. */
    private val tipOffsetPx: Float = 10f,
    minCutoff: Float = 1.0f,
    beta: Float = 0.02f,
    private val minConfidence: Float = 0.5f,
) {
    var delegate = "GPU"
        private set
    private var landmarker: HandLandmarker = try {
        make(context, Delegate.GPU)
    } catch (e: Throwable) {
        Log.w("Fingertip", "GPU delegate failed, using CPU", e)
        delegate = "CPU"
        make(context, Delegate.CPU)
    }
    private val fx = OneEuro(minCutoff, beta)
    private val fy = OneEuro(minCutoff, beta)
    private var lastTs = -1L

    private fun make(context: Context, d: Delegate): HandLandmarker {
        val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(d).build()
        val opts = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        return HandLandmarker.createFromOptions(context, opts)
    }

    fun reset() {
        fx.reset()
        fy.reset()
    }

    fun close() = landmarker.close()

    /** [frame] must be upright (already rotated to match what the user sees). */
    fun detect(frame: Bitmap, timestampMs: Long): FingerReading? {
        // MediaPipe needs strictly increasing timestamps in VIDEO mode.
        var ts = timestampMs
        if (ts <= lastTs) ts = lastTs + 1
        lastTs = ts

        val t0 = SystemClock.elapsedRealtime()
        val image = BitmapImageBuilder(frame).build()
        val res = try {
            landmarker.detectForVideo(image, ts)
        } catch (e: Exception) {
            // Some GPUs (and emulators) create the GPU delegate but fail at inference: switch to CPU once.
            if (delegate != "GPU") throw e
            Log.w("Fingertip", "GPU inference failed, switching to CPU", e)
            delegate = "CPU"
            try {
                landmarker.close()
            } catch (_: Exception) {
            }
            landmarker = make(context, Delegate.CPU)
            landmarker.detectForVideo(image, ts)
        }
        val detectMs = SystemClock.elapsedRealtime() - t0

        val lm = res.landmarks().firstOrNull()
        val confidence = res.handedness().firstOrNull()?.firstOrNull()?.score() ?: 0f
        if (lm == null || lm.size < 21 || confidence < minConfidence) {
            reset()
            return null
        }
        val w = frame.width.toFloat()
        val h = frame.height.toFloat()
        val aspect = w / h
        val tip = lm[8]
        val dip = lm[7]
        var px = tip.x() * w
        var py = tip.y() * h
        if (tipOffsetPx > 0) {
            val vx = (tip.x() - dip.x()) * w
            val vy = (tip.y() - dip.y()) * h
            val len = hypot(vx, vy)
            if (len > 1e-3f) {
                px += vx / len * tipOffsetPx
                py += vy / len * tipOffsetPx
            }
        }
        val sx = fx.filter(px, ts) / w
        val sy = fy.filter(py, ts) / h

        fun extended(t: Int, pip: Int): Boolean {
            val wr = lm[0]
            fun d(i: Int) = hypot((lm[i].x() - wr.x()) * aspect, lm[i].y() - wr.y())
            return d(t) > d(pip) * 1.05f
        }
        val pointing = extended(8, 6) && !extended(12, 10) && !extended(16, 14) && !extended(20, 18)
        val flat = FloatArray(42)
        for (i in 0 until 21) {
            flat[i * 2] = lm[i].x()
            flat[i * 2 + 1] = lm[i].y()
        }
        return FingerReading(sx.coerceIn(0f, 1f), sy.coerceIn(0f, 1f), pointing, confidence, flat, detectMs)
    }
}
