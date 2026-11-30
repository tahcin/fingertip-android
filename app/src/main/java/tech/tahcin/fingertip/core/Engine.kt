// The real-time part of Fingertip. Runs entirely on the phone: camera frames, fingertip tracking, hit
// testing against the panel map, speech, sound and haptics. No model is called inside this loop.
package tech.tahcin.fingertip.core

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.min

class FrameState(
    val frame: Bitmap,
    val reading: FingerReading?,
    val hover: Button?,
    val target: Button?,
    val map: PanelMap?,
)

interface EngineEvents {
    fun onFrame(state: FrameState) {}
    fun onButton(b: Button?) {}
    fun onStepReached(index: Int) {}
    /** A step was pressed (the finger dwelt on it, then moved on). */
    fun onPressed(button: Button, index: Int) {}
    fun onTaskDone() {}
    fun onPanelMoved() {}
    fun onFps(fps: Float, detectMs: Float, delegate: String) {}
}

class Engine(
    private val tracker: FingerTracker,
    private val sound: Sound,
    private val speaker: Speaker,
    private val haptics: Haptics,
) {
    var events: EngineEvents = object : EngineEvents {}

    @Volatile var map: PanelMap? = null
        private set
    @Volatile var latestFrame: Bitmap? = null
        private set

    private val debouncer = Debouncer(110, 1500)
    private var frames = 0
    private var fpsAt = SystemClock.elapsedRealtime()
    private var detectSum = 0L

    // Task guidance
    @Volatile var steps: List<Button> = emptyList()
        private set
    @Volatile var stepIndex = -1
        private set
    private var dwellSince = 0L
    private var dwelled = false
    private var lastHintAt = 0L

    // Panel motion check
    private var reference: IntArray? = null
    private var movedSince = 0L
    private var lastMotionCheck = 0L
    @Volatile var motionCheck = true
    @Volatile var paused = false

    @Synchronized
    fun setMap(m: PanelMap?) {
        map = m
        debouncer.reset()
        reference = if (m != null) latestFrame?.let(::motionFrame) else null
        movedSince = 0
    }

    @Synchronized
    fun setTask(s: List<Button>) {
        steps = s
        stepIndex = if (s.isNotEmpty()) 0 else -1
        dwellSince = 0
        dwelled = false
        lastHintAt = 0
        if (s.isNotEmpty()) sound.startGuide()
    }

    @Synchronized
    fun cancelTask() {
        steps = emptyList()
        stepIndex = -1
        sound.stopGuide()
    }

    /** Move on to the next step (also bound to a button and the volume key). */
    @Synchronized
    fun advance() {
        if (stepIndex < 0) return
        events.onPressed(steps[stepIndex], stepIndex)
        stepIndex += 1
        dwellSince = 0
        dwelled = false
        lastHintAt = 0
        if (stepIndex >= steps.size) {
            cancelTask()
            sound.earcon(Earcon.MAPPED)
            events.onTaskDone()
        } else {
            events.onStepReached(stepIndex)
            speaker.speak("Next: ${steps[stepIndex].label}.", interrupt = false)
        }
    }

    /**
     * Called on the camera thread for every upright frame. Hand detection runs outside the lock so the
     * UI thread never waits on a slow frame.
     */
    fun onFrame(frame: Bitmap) {
        latestFrame = frame
        val now = SystemClock.elapsedRealtime()
        val reading = if (paused) null else tracker.detect(frame, now)
        process(frame, now, reading)
    }

    @Synchronized
    private fun process(frame: Bitmap, now: Long, reading: FingerReading?) {
        if (reading != null) detectSum += reading.detectMs
        frames++
        if (now - fpsAt > 1000) {
            events.onFps(frames * 1000f / (now - fpsAt), if (frames > 0) detectSum.toFloat() / frames else 0f, tracker.delegate)
            frames = 0
            detectSum = 0
            fpsAt = now
        }

        val m = map
        val buttons = m?.buttons ?: emptyList()
        val raw = reading?.let { buttonAt(buttons, it.x, it.y) }
        when (val ev = debouncer.update(raw, now)) {
            is Debouncer.Event.Enter -> {
                events.onButton(ev.button)
                val isTarget = stepIndex >= 0 && steps.getOrNull(stepIndex)?.id == ev.button.id
                if (!isTarget) {
                    sound.earcon(Earcon.ENTER, ev.button.centerX * 2 - 1)
                    haptics.tick()
                    if (ev.shouldSpeak) speaker.speak(ev.button.label)
                }
            }
            is Debouncer.Event.Leave -> {
                events.onButton(null)
                if (raw == null && reading != null && buttons.isNotEmpty()) sound.earcon(Earcon.EDGE)
            }
            null -> Unit
        }

        guide(now, reading)
        checkMotion(now, frame, reading)
        events.onFrame(FrameState(frame, reading, debouncer.current, steps.getOrNull(stepIndex), m))
    }

    private fun guide(now: Long, reading: FingerReading?) {
        if (stepIndex < 0) return
        val target = steps[stepIndex]
        if (reading == null) {
            sound.updateGuide(1f, 0f, 0f)
            return
        }
        val dir = directionTo(target, reading.x, reading.y)
        sound.updateGuide(min(1f, dir.distance / 0.5f), dir.dx, dir.dy)
        if (dir.distance == 0f) {
            if (dwellSince == 0L) dwellSince = now
            if (!dwelled && now - dwellSince > 350) {
                dwelled = true
                sound.earcon(Earcon.SUCCESS)
                haptics.press()
                speaker.speak("On ${target.label}. Press it now.")
                events.onStepReached(stepIndex)
            }
        } else {
            // Pressed and moved away: the next key becomes the target.
            if (dwelled && now - dwellSince > 900) {
                advance()
                return
            }
            dwellSince = 0
            if (!dwelled && now - lastHintAt > 2600) {
                lastHintAt = now
                speaker.speak("${target.label}: move ${spokenDirection(dir.dx, dir.dy)}.", interrupt = false)
            }
        }
    }

    private var motionW = 0
    private var motionH = 0

    private fun motionFrame(frame: Bitmap): IntArray {
        val landscape = frame.width >= frame.height
        motionW = if (landscape) 48 else 36
        motionH = if (landscape) 36 else 48
        val small = Bitmap.createScaledBitmap(frame, motionW, motionH, true)
        val px = IntArray(motionW * motionH)
        small.getPixels(px, 0, motionW, 0, 0, motionW, motionH)
        for (i in px.indices) {
            val c = px[i]
            px[i] = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
        }
        return px
    }

    /** Compares the panel area (outside the hand) with the frame captured at mapping time. */
    private fun checkMotion(now: Long, frame: Bitmap, hand: FingerReading?) {
        val ref = reference ?: return
        if (!motionCheck || map == null || now - lastMotionCheck < 400) return
        lastMotionCheck = now
        val cur = motionFrame(frame)
        if (cur.size != ref.size) return
        var hx0 = 2f
        var hx1 = -1f
        var hy0 = 2f
        var hy1 = -1f
        if (hand != null) {
            for (i in 0 until 21) {
                val x = hand.landmarks[i * 2]
                val y = hand.landmarks[i * 2 + 1]
                hx0 = min(hx0, x); hx1 = maxOf(hx1, x)
                hy0 = min(hy0, y); hy1 = maxOf(hy1, y)
            }
            // The arm extends beyond the landmarks, so mask generously.
            hx0 -= 0.12f; hx1 += 0.12f; hy0 -= 0.12f; hy1 = 1f
        }
        var sum = 0L
        var n = 0
        for (y in 0 until motionH) {
            for (x in 0 until motionW) {
                val nx = x.toFloat() / motionW
                val ny = y.toFloat() / motionH
                if (nx in hx0..hx1 && ny in hy0..hy1) continue
                sum += abs(cur[y * motionW + x] - ref[y * motionW + x])
                n++
            }
        }
        val diff = if (n > 0) sum.toFloat() / n else 0f
        if (diff > 18) {
            if (movedSince == 0L) movedSince = now
            if (now - movedSince > 1500) {
                movedSince = 0
                reference = cur
                events.onPanelMoved()
            }
        } else {
            movedSince = 0
        }
    }

    /** A crop of the latest frame, [crop] as [y0, x0, y1, x1] normalised. */
    fun snapshot(crop: FloatArray? = null): Bitmap? {
        val f = latestFrame ?: return null
        if (crop == null) return f
        val x0 = (crop[1] * f.width).toInt().coerceIn(0, f.width - 1)
        val y0 = (crop[0] * f.height).toInt().coerceIn(0, f.height - 1)
        val x1 = (crop[3] * f.width).toInt().coerceIn(x0 + 1, f.width)
        val y1 = (crop[2] * f.height).toInt().coerceIn(y0 + 1, f.height)
        return Bitmap.createBitmap(f, x0, y0, x1 - x0, y1 - y0)
    }
}
