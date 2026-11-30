// The real-time part of Fingertip. Runs entirely on the phone: camera frames, fingertip tracking, hit
// testing against the panel map, speech, sound and haptics. No model is called inside this loop.
package tech.tahcin.fingertip.core

import android.graphics.Bitmap
import android.os.SystemClock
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
    /** The panel left the camera view (true) or was found again (false). */
    fun onLost(lost: Boolean) {}
    /** Guidance messages, so the app can caption them. */
    fun onSpeak(text: String) {}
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

    @Volatile var paused = false

    /** What to say when the finger reaches the target key (pressing, or placing a bump dot in label mode). */
    @Volatile var dwellPrompt: (String) -> String = { label -> "On $label. Press it now." }

    // Handheld tracking: the keys as mapped, the panel's look at that moment, and where it is now.
    private var base: PanelMap? = null
    private var trackRef: TrackRef? = null
    private var trackState = Alignment(1.0, 0.0, 0.0, 1.0)
    private var lastTrack = 0L
    private var lowSince = 0L
    private var lastReacquire = 0L
    @Volatile var lost = false
        private set

    @Synchronized
    fun setMap(m: PanelMap?) {
        map = m
        debouncer.reset()
        base = m
        trackRef = if (m != null) latestFrame?.let { TrackRef(grayFrom(it)) } else null
        trackState = Alignment(1.0, 0.0, 0.0, 1.0)
        lost = false
        lowSince = 0
    }

    private fun say(text: String, interrupt: Boolean) {
        speaker.speak(text, interrupt)
        events.onSpeak(text)
    }

    /** The key's box where the panel is now (tracking replaces the key objects as the phone moves). */
    private fun current(b: Button): Button = map?.buttons?.firstOrNull { it.id == b.id } ?: b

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
            say("Next: ${spoken(steps[stepIndex].label)}.", false)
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

        follow(now, frame, reading)
        val m = map
        val buttons = m?.buttons ?: emptyList()
        // While the panel is lost, no key is named: a wrong name is worse than silence.
        val raw = if (lost) null else reading?.let { buttonAt(buttons, it.x, it.y) }
        when (val ev = debouncer.update(raw, now)) {
            is Debouncer.Event.Enter -> {
                events.onButton(ev.button)
                val isTarget = stepIndex >= 0 && steps.getOrNull(stepIndex)?.id == ev.button.id
                if (!isTarget) {
                    sound.earcon(Earcon.ENTER, ev.button.centerX * 2 - 1)
                    haptics.tick()
                    if (ev.shouldSpeak) speaker.speak(spoken(ev.button.label))
                }
            }
            is Debouncer.Event.Leave -> {
                events.onButton(null)
                if (raw == null && reading != null && buttons.isNotEmpty()) sound.earcon(Earcon.EDGE)
            }
            null -> Unit
        }

        guide(now, reading)
        events.onFrame(FrameState(frame, reading, debouncer.current, steps.getOrNull(stepIndex)?.let(::current), m))
    }

    private fun guide(now: Long, reading: FingerReading?) {
        if (stepIndex < 0) return
        val target = current(steps[stepIndex])
        if (reading == null || lost) {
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
                say(dwellPrompt(spoken(target.label)), true)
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
                say("${spoken(target.label)}: move ${spokenDirection(dir.dx, dir.dy)}.", false)
            }
        }
    }

    /** Re-locates the panel a few times a second so the keys stay on it while the phone moves in a hand. */
    private fun follow(now: Long, frame: Bitmap, hand: FingerReading?) {
        val b = base ?: return
        val ref = trackRef ?: return
        if (now - lastTrack < 250) return
        lastTrack = now
        val cur = grayFrom(frame)
        var mask: Rect? = null
        if (hand != null) {
            var x0 = 1f; var y0 = 1f; var x1 = 0f; var y1 = 0f
            for (i in 0 until 21) {
                val x = hand.landmarks[i * 2]; val y = hand.landmarks[i * 2 + 1]
                x0 = min(x0, x); y0 = min(y0, y); x1 = maxOf(x1, x); y1 = maxOf(y1, y)
            }
            mask = Rect(x0 - 0.08f, y0 - 0.08f, x1 + 0.08f, 1f)
        }
        var a = track(ref, cur, trackState, mask)
        if (a.confidence < 0.35 && now - lastReacquire > 1000) {
            // Lost it: try a full search to find the panel again.
            lastReacquire = now
            val wide = align(ref.gray, cur)
            if (wide.confidence > a.confidence) a = wide
        }
        if (a.confidence >= 0.35) {
            trackState = a
            lowSince = 0
            map = PanelMap(b.name, b.buttons.map { Button(it.id, it.label, moveBox(it.box, a)) }, b.display?.let { moveBox(it, a) }, b.source, b.ms, b.createdAt)
            if (lost) {
                lost = false
                events.onLost(false)
            }
        } else {
            if (lowSince == 0L) lowSince = now
            if (!lost && now - lowSince > 900) {
                lost = true
                debouncer.reset()
                events.onButton(null)
                events.onLost(true)
            }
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
