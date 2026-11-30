// Pure hit-testing helpers for a map of labelled panel keys.
// All coordinates are normalised 0..1 in image space (y grows downward).
package tech.tahcin.fingertip.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

enum class Source(val wire: String) { ON_DEVICE("on_device"), IN_CLOUD("in_cloud") }

/** box is [ymin, xmin, ymax, xmax], normalised 0..1 (Gemini box order). */
class Button(val id: String, val label: String, val box: FloatArray) {
    val centerX get() = (box[1] + box[3]) / 2
    val centerY get() = (box[0] + box[2]) / 2
}

class PanelMap(
    val name: String,
    val buttons: List<Button>,
    val display: FloatArray?,
    val source: Source,
    val ms: Long,
    val createdAt: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("name", name)
        put("source", source.wire)
        put("ms", ms)
        put("createdAt", createdAt)
        display?.let { put("display", JSONArray(it.map(Float::toDouble))) }
        put("buttons", JSONArray(buttons.map { b ->
            JSONObject().put("id", b.id).put("label", b.label).put("box", JSONArray(b.box.map(Float::toDouble)))
        }))
    }.toString()

    companion object {
        fun fromJson(s: String): PanelMap? = try {
            val o = JSONObject(s)
            fun box(a: JSONArray) = FloatArray(4) { a.getDouble(it).toFloat() }
            val arr = o.getJSONArray("buttons")
            PanelMap(
                name = o.getString("name"),
                buttons = (0 until arr.length()).map {
                    val b = arr.getJSONObject(it)
                    Button(b.getString("id"), b.getString("label"), box(b.getJSONArray("box")))
                },
                display = o.optJSONArray("display")?.let(::box),
                source = if (o.optString("source") == "on_device") Source.ON_DEVICE else Source.IN_CLOUD,
                ms = o.optLong("ms"),
                createdAt = o.optLong("createdAt"),
            )
        } catch (_: Exception) {
            null
        }
    }
}

data class Direction(val dx: Float, val dy: Float, val distance: Float)

private fun area(b: Button): Float {
    val (y0, x0, y1, x1) = b.box
    return maxOf(0f, y1 - y0) * maxOf(0f, x1 - x0)
}

private fun contains(b: Button, x: Float, y: Float): Boolean {
    val (y0, x0, y1, x1) = b.box
    return x >= x0 && x <= x1 && y >= y0 && y <= y1
}

/**
 * Key under the point. Picks the smallest containing box (so a small key inside a larger region wins).
 * If none contains it, returns the nearest key within [padding], else null.
 */
fun buttonAt(buttons: List<Button>, x: Float, y: Float, padding: Float = 0.01f): Button? {
    var best: Button? = null
    var bestArea = Float.MAX_VALUE
    for (b in buttons) {
        if (contains(b, x, y)) {
            val a = area(b)
            if (a < bestArea) {
                best = b
                bestArea = a
            }
        }
    }
    if (best != null) return best
    var nearest: Button? = null
    var nearestD = padding
    for (b in buttons) {
        val d = directionTo(b, x, y).distance
        if (d <= nearestD) {
            nearest = b
            nearestD = d
        }
    }
    return nearest
}

/**
 * Vector from the finger to the nearest point of the key (0 on an axis where the finger is already within
 * the key's span), so "move right" stops once the finger is in the right column.
 */
fun directionTo(button: Button, x: Float, y: Float): Direction {
    val (y0, x0, y1, x1) = button.box
    val dx = if (x < x0) x0 - x else if (x > x1) x1 - x else 0f
    val dy = if (y < y0) y0 - y else if (y > y1) y1 - y else 0f
    return Direction(dx, dy, hypot(dx, dy))
}

/** Words for a movement. dx > 0 means move right, dy > 0 means move down. */
fun spokenDirection(dx: Float, dy: Float, deadZone: Float = 0.01f): String {
    val ax = abs(dx)
    val ay = abs(dy)
    val useX = ax > deadZone && ax > ay * 0.4f
    val useY = ay > deadZone && ay > ax * 0.4f
    val h = if (dx > 0) "right" else "left"
    val v = if (dy > 0) "down" else "up"
    return when {
        useX && useY -> "$v and $h"
        useY -> v
        useX -> h
        else -> "here"
    }
}

/**
 * Smooths key changes so a finger on a boundary does not flicker between neighbours. A new value is reported
 * only after it has been stable for [stableMs]. An enter event is not spoken again when the same label was
 * announced within [repeatMs] and the finger never left all keys.
 */
class Debouncer(private val stableMs: Long = 120, private val repeatMs: Long = 1500) {
    sealed class Event {
        data class Enter(val button: Button, val shouldSpeak: Boolean) : Event()
        data class Leave(val button: Button) : Event()
    }

    var current: Button? = null
        private set
    private var candidate: Button? = null
    private var candidateSince = 0L
    private var lastSpokenLabel: String? = null
    private var lastSpokenAt = Long.MIN_VALUE / 2
    private var leftSinceSpoken = true

    fun update(raw: Button?, nowMs: Long): Event? {
        if (raw?.id != candidate?.id) {
            candidate = raw
            candidateSince = nowMs
        }
        if (raw?.id == current?.id) return null
        if (nowMs - candidateSince < stableMs) return null
        val prev = current
        current = candidate
        val b = current
        if (b == null) {
            leftSinceSpoken = true
            return prev?.let { Event.Leave(it) }
        }
        val repeat = b.label == lastSpokenLabel && nowMs - lastSpokenAt < repeatMs && !leftSinceSpoken
        if (!repeat) {
            lastSpokenLabel = b.label
            lastSpokenAt = nowMs
            leftSinceSpoken = false
        }
        return Event.Enter(b, !repeat)
    }

    fun reset() {
        current = null
        candidate = null
        lastSpokenLabel = null
        lastSpokenAt = Long.MIN_VALUE / 2
        leftSinceSpoken = true
    }
}
