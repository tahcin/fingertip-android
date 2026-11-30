// On-device audio: earcons and a parking-sensor style guidance tone, synthesised into one low-latency
// stereo AudioTrack. No files, no network.
package tech.tahcin.fingertip.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

enum class Earcon { ENTER, EDGE, SUCCESS, ERROR, MAPPED }

class Sound {
    private enum class Wave { SINE, TRIANGLE }

    private class Note(
        val freq: Double,
        val at: Double,
        val dur: Double,
        val wave: Wave = Wave.SINE,
        val gain: Double = 0.25,
        val to: Double? = null,
    )

    /** A scheduled voice in the mixer. Times are in samples. */
    private class Voice(val n: Note, val start: Long, val pan: Float, val freqMul: Double = 1.0) {
        var phase = 0.0
    }

    private val rate = 48000
    private val voices = ArrayList<Voice>()
    private val lock = Object()
    private var clock = 0L // samples written so far
    @Volatile private var running = true
    private var thread: Thread? = null
    @Volatile var masterGain = 0.8f

    // Guidance state (written from the camera thread, read by the audio thread).
    @Volatile private var guiding = false
    @Volatile private var guideDistance = 1f
    @Volatile private var guidePan = 0f
    @Volatile private var guideDy = 0f
    private var guideNextAt = 0L
    private var humPhase = 0.0
    private var humLevel = 0.0
    private var panSmooth = 0f

    private val earcons: Map<Earcon, List<Note>> = mapOf(
        // Soft wooden tick.
        Earcon.ENTER to listOf(
            Note(1400.0, 0.0, 0.035, Wave.TRIANGLE, 0.18),
            Note(2800.0, 0.0, 0.02, Wave.SINE, 0.05),
        ),
        // Low muffled thud with a downward glide.
        Earcon.EDGE to listOf(Note(160.0, 0.0, 0.11, Wave.SINE, 0.4, to = 90.0)),
        // Two-note rise (E5 to A5).
        Earcon.SUCCESS to listOf(Note(659.0, 0.0, 0.07), Note(880.0, 0.055, 0.065)),
        // Two quick low notes, a gentle "uh-oh" rather than a buzzer.
        Earcon.ERROR to listOf(
            Note(330.0, 0.0, 0.05, Wave.TRIANGLE),
            Note(247.0, 0.055, 0.06, Wave.TRIANGLE),
        ),
        // Bright three-note chime (C6, E6, G6), overlapping.
        Earcon.MAPPED to listOf(
            Note(1047.0, 0.0, 0.09, gain = 0.18),
            Note(1319.0, 0.03, 0.08, gain = 0.16),
            Note(1568.0, 0.06, 0.06, gain = 0.14),
        ),
    )

    fun start() {
        if (thread != null) return
        running = true
        thread = Thread({ loop() }, "fingertip-audio").apply { start() }
    }

    fun release() {
        running = false
        thread?.join(300)
        thread = null
    }

    /** [pan] -1 (left) to 1 (right). */
    fun earcon(kind: Earcon, pan: Float = 0f) {
        synchronized(lock) {
            val now = clock + (rate * 0.01).toLong()
            for (n in earcons.getValue(kind)) voices += Voice(n, now + (n.at * rate).toLong(), pan)
        }
    }

    fun startGuide() {
        guideDistance = 1f
        guidePan = 0f
        guiding = true
    }

    /**
     * [distance01] 0 = on target, 1 = far. [dx], [dy] point where the finger should move
     * (dx > 0 right, dy > 0 down).
     */
    fun updateGuide(distance01: Float, dx: Float, dy: Float) {
        guideDistance = distance01.coerceIn(0f, 1f)
        val len = sqrt(dx * dx + dy * dy)
        guidePan = if (len > 1e-4f) (dx / len * 0.9f).coerceIn(-1f, 1f) else 0f
        guideDy = dy
    }

    fun stopGuide() {
        guiding = false
    }

    val isGuiding get() = guiding

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        // Low-latency mode first; some devices (and emulators) refuse it, so fall back to a plain track.
        val track = makeTrack(minBuf, lowLatency = true) ?: makeTrack(minBuf, lowLatency = false) ?: run {
            Log.w("Fingertip", "No audio output; earcons and guidance beeps are off")
            return
        }
        track.play()
        val frames = 240 // 5 ms
        val out = ShortArray(frames * 2)
        val l = DoubleArray(frames)
        val r = DoubleArray(frames)
        try {
            while (running) {
                java.util.Arrays.fill(l, 0.0)
                java.util.Arrays.fill(r, 0.0)
                synchronized(lock) {
                    scheduleGuide(frames)
                    mixVoices(l, r, frames)
                    clock += frames
                }
                mixHum(l, r, frames)
                val g = masterGain
                for (i in 0 until frames) {
                    out[i * 2] = (l[i] * g).coerceIn(-1.0, 1.0).times(32767).toInt().toShort()
                    out[i * 2 + 1] = (r[i] * g).coerceIn(-1.0, 1.0).times(32767).toInt().toShort()
                }
                track.write(out, 0, out.size)
            }
        } finally {
            track.stop()
            track.release()
        }
    }

    private fun makeTrack(minBuf: Int, lowLatency: Boolean): AudioTrack? = try {
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, 4 * 1024))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .apply { if (lowLatency) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
            .build()
    } catch (e: Exception) {
        Log.w("Fingertip", "AudioTrack (lowLatency=$lowLatency) failed", e)
        null
    }

    /** Parking-sensor beeps: faster and higher as the finger gets closer; panned toward the target. */
    private fun scheduleGuide(frames: Int) {
        if (!guiding || guideDistance <= 0.001f) {
            guideNextAt = clock
            return
        }
        if (guideNextAt < clock) guideNextAt = clock + (rate * 0.01).toLong()
        while (guideNextAt < clock + frames) {
            val k = sqrt(guideDistance.toDouble())
            val interval = 0.07 + 0.55 * k // 70 ms near, 620 ms far
            val freq = 880 - 440 * k // 440 Hz far, 880 Hz near
            // Slight pitch bias by vertical direction: target above sounds a touch higher.
            val bias = if (guideDy < 0) 1.06 else if (guideDy > 0) 0.94 else 1.0
            voices += Voice(Note(freq, 0.0, 0.045, gain = 0.22), guideNextAt, guidePan, bias)
            guideNextAt += (interval * rate).toLong()
        }
    }

    private fun mixVoices(l: DoubleArray, r: DoubleArray, frames: Int) {
        val it = voices.iterator()
        while (it.hasNext()) {
            val v = it.next()
            val n = v.n
            val lenS = (n.dur * rate).toLong()
            val endS = v.start + lenS
            if (endS < clock) {
                it.remove()
                continue
            }
            val (pl, pr) = panGains(v.pan)
            val attack = 0.006
            // Exponential decay from peak to about -68 dB at the end of the note.
            val k = ln(2500.0) / maxOf(0.001, n.dur - attack)
            for (i in 0 until frames) {
                val s = clock + i
                if (s < v.start || s >= endS) continue
                val t = (s - v.start).toDouble() / rate
                val f = if (n.to != null) n.freq * Math.pow(n.to / n.freq, t / n.dur) else n.freq
                v.phase += 2 * PI * f * v.freqMul / rate
                val env = if (t < attack) t / attack else exp(-k * (t - attack))
                val x = wave(n.wave, v.phase) * n.gain * env
                l[i] += x * pl
                r[i] += x * pr
            }
        }
    }

    /** At distance 0 the beeps merge into a steady soft tone. */
    private fun mixHum(l: DoubleArray, r: DoubleArray, frames: Int) {
        val target = if (guiding && guideDistance <= 0.001f) 0.08 else 0.0
        if (target == 0.0 && humLevel < 1e-4) {
            humLevel = 0.0
            return
        }
        panSmooth += (guidePan - panSmooth) * 0.2f
        val (pl, pr) = panGains(panSmooth)
        for (i in 0 until frames) {
            humLevel += (target - humLevel) * 0.002
            humPhase += 2 * PI * 988 / rate
            val x = sin(humPhase) * humLevel
            l[i] += x * pl
            r[i] += x * pr
        }
        if (humPhase > 2 * PI * 1000) humPhase %= (2 * PI)
    }

    private fun panGains(pan: Float): Pair<Double, Double> {
        val a = (pan.coerceIn(-1f, 1f) + 1) * PI / 4
        return cos(a) * 1.414 to sin(a) * 1.414
    }

    private fun wave(w: Wave, phase: Double): Double = when (w) {
        Wave.SINE -> sin(phase)
        Wave.TRIANGLE -> {
            val p = (phase / (2 * PI)) % 1.0
            4 * abs(p - 0.5) - 1
        }
    }
}
