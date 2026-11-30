// Code checks every plan before a blind person is guided through it. The model proposes; these rules decide.
// A line-for-line port of the web app's plan.ts and intent.ts, so every platform behaves the same.
package tech.tahcin.fingertip.core

import kotlin.math.roundToInt

private val WORDS = mapOf(
    "zero" to 0.0, "one" to 1.0, "a" to 1.0, "an" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0, "five" to 5.0,
    "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0, "ten" to 10.0, "eleven" to 11.0, "twelve" to 12.0,
    "fifteen" to 15.0, "twenty" to 20.0, "thirty" to 30.0, "forty" to 40.0, "forty-five" to 45.0, "fifty" to 50.0,
    "sixty" to 60.0, "ninety" to 90.0, "half" to 0.5,
)

private fun num(tok: String): Double? =
    if (Regex("^\\d+(\\.\\d+)?$").matches(tok)) tok.toDouble() else WORDS[tok]

/** "reheat for two minutes" -> 120, "90 seconds" -> 90, "1 minute 30" -> 90, "half a minute" -> 30. */
fun parseDuration(text: String): Int? {
    val toks = text.lowercase().replace(Regex("[^a-z0-9.\\- ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
    var total = 0.0
    var found = false
    for (i in toks.indices) {
        val n = num(toks[i]) ?: continue
        val unit = if (toks.getOrNull(i + 1) == "and" || toks.getOrNull(i + 1) == "a") toks.getOrNull(i + 2) else toks.getOrNull(i + 1)
        if (unit != null && unit.startsWith("min")) {
            total += n * 60; found = true
        } else if (unit != null && unit.startsWith("sec")) {
            total += n; found = true
        } else if (found && i == toks.size - 1) {
            total += n // "1 minute 30"
        }
    }
    return if (found && total > 0) total.roundToInt() else null
}

/** Digits a microwave expects for a duration: 120 s -> "200", 90 s -> "130", 30 s -> "30". */
fun durationDigits(seconds: Int): String {
    val m = seconds / 60
    val s = seconds % 60
    return if (m > 0) "$m${s.toString().padStart(2, '0')}" else s.toString()
}

private fun isDigitKey(b: Button) = Regex("^(number\\s*)?\\d$", RegexOption.IGNORE_CASE).matches(b.label.trim())
private fun digitOf(b: Button) = b.label.replace(Regex("\\D"), "")
private fun isStart(b: Button) = Regex("\\bstart\\b", RegexOption.IGNORE_CASE).containsMatchIn(b.label)
private fun isClock(b: Button) =
    Regex("\\b(clock|timer|kitchen timer)\\b", RegexOption.IGNORE_CASE).containsMatchIn(b.label) &&
        !Regex("cook", RegexOption.IGNORE_CASE).containsMatchIn(b.label)
private fun isTimeCook(b: Button) = Regex("(time\\s*cook|cook\\s*time|cook\\s*timer)", RegexOption.IGNORE_CASE).containsMatchIn(b.label)

data class Check(val ok: Boolean, val problems: List<String>)

/** Rules for timed cooking tasks. Other tasks pass if every step is a real key and Start (if any) is last. */
fun checkPlan(goal: String, steps: List<Button>): Check {
    val problems = ArrayList<String>()
    if (steps.isEmpty()) problems += "no steps"
    val startAt = steps.indexOfFirst(::isStart)
    if (startAt >= 0 && startAt != steps.size - 1) problems += "Start is not the last key"
    val secs = parseDuration(goal)
    if (secs != null) {
        if (steps.any(::isClock)) problems += "it uses the Clock key, which sets the time of day"
        val typed = steps.filter(::isDigitKey).joinToString("") { digitOf(it) }
        if (typed != durationDigits(secs)) problems += "it types ${typed.ifEmpty { "no digits" }} instead of ${durationDigits(secs)}"
        if (startAt < 0) problems += "it never presses Start"
    }
    return Check(problems.isEmpty(), problems)
}

/** A safe plan built by code alone for timed cooking, used instantly or if both models fail the check. */
fun rulePlan(goal: String, buttons: List<Button>): List<Button>? {
    val secs = parseDuration(goal) ?: return null
    val out = ArrayList<Button>()
    buttons.firstOrNull(::isTimeCook)?.let { out += it }
    for (d in durationDigits(secs)) {
        out += buttons.firstOrNull { isDigitKey(it) && digitOf(it) == d.toString() } ?: return null
    }
    out += buttons.firstOrNull(::isStart) ?: return null
    return out
}

// ---------- Fast, deterministic understanding of common commands (intent.ts) ----------

enum class Intent(val wire: String) {
    MAP("map"), GUIDE("guide"), FIND("find"), READ_DISPLAY("read_display"), DESCRIBE("describe"), LIST("list"),
    STOP("stop"), HELP("help"), REPEAT("repeat"), LABEL("label"), UNKNOWN("unknown");

    val spoken get() = wire.replace("_", " ")

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.wire == s } ?: UNKNOWN
    }
}

private val DIGIT_WORDS = mapOf(
    "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
    "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
)

private fun norm(s: String) = s.lowercase().replace(Regex("number\\s*"), "").replace(Regex("[^a-z0-9 ]"), " ")
    .replace(Regex("\\s+"), " ").trim()

/** Finds the key whose label best matches a spoken name ("start", "the 5", "plus thirty seconds"). */
fun matchKey(spoken: String, buttons: List<Button>): Button? {
    var q = norm(spoken).replace(Regex("^(the|a|an)\\s+"), "").replace(Regex("\\s+(button|key)$"), "")
    DIGIT_WORDS[q]?.let { q = it }
    var best: Button? = null
    var bestScore = 0.0
    for (b in buttons) {
        val l = norm(b.label)
        var s = 0.0
        if (l == q) s = 3.0
        else if (l.split(" ").contains(q) || l.startsWith("$q ")) s = 2.0
        else if (q.length > 2 && l.contains(q)) s = 1.5
        else {
            val qw = q.split(" ").filter { it.length > 2 }
            val hits = qw.count { l.contains(it) }
            if (qw.isNotEmpty() && hits > 0) s = hits.toDouble() / qw.size
        }
        if (s > bestScore) {
            bestScore = s
            best = b
        }
    }
    return if (bestScore >= 1) best else null
}

data class Quick(val intent: Intent, val key: Button? = null, val goal: String? = null)

fun quickIntent(text: String, buttons: List<Button>): Quick? {
    val t = text.lowercase().trim()
    if (Regex("^(stop|cancel|quiet|pause|never mind)\\b").containsMatchIn(t)) return Quick(Intent.STOP)
    // Checked before "help" so "help me put bump dots on the keys" is not read as a request for help.
    if (Regex("(bump dot|label (my|the) (keys|buttons)|mark (my|the) (keys|buttons)|stick(er)?s? on)").containsMatchIn(t)) return Quick(Intent.LABEL)
    if (Regex("^(help|what can i (say|do))").containsMatchIn(t)) return Quick(Intent.HELP)
    if (Regex("^(repeat|say (that|it) again|again|what did you say)").containsMatchIn(t)) return Quick(Intent.REPEAT)
    if (Regex("(display|screen|what does it (say|show)|what.*showing)").containsMatchIn(t)) return Quick(Intent.READ_DISPLAY)
    if (Regex("^(map|scan|read the (panel|buttons|keys)|map (it|this)|look again)").containsMatchIn(t)) return Quick(Intent.MAP)
    if (Regex("^(describe|what is on|what's on|what keys|layout)").containsMatchIn(t)) return Quick(Intent.DESCRIBE)
    if (Regex("^(list|read out|name) (all )?(the )?(keys|buttons)").containsMatchIn(t)) return Quick(Intent.LIST)
    Regex("^(where is|where's|where are|find|take me to|go to|show me|point me to)\\s+(.+)$").find(t)?.let { m ->
        matchKey(m.groupValues[2], buttons)?.let { return Quick(Intent.FIND, key = it) }
    }
    if (parseDuration(t) != null) return Quick(Intent.GUIDE, goal = text)
    // "make popcorn", "defrost", "beverage please": a request that names a programme key goes straight to it.
    val words = norm(t).split(" ").filter { it.length >= 4 }
    val common = setOf("start", "stop", "clear", "time", "power", "level")
    for (b in buttons) {
        if (Regex("^(number\\s*)?\\d$", RegexOption.IGNORE_CASE).matches(b.label.trim())) continue
        val lw = norm(b.label).split(" ").filter { it.length >= 4 && it !in common }
        // Every distinctive word of the key must be said ("frozen pizza", not just "frozen"), else the model decides.
        if (lw.isNotEmpty() && lw.all { w -> w in words || w.removeSuffix("s") in words || "${w}s" in words }) {
            return Quick(Intent.FIND, key = b, goal = text)
        }
    }
    return null
}

/** Natural spoken names: "Number 2" -> "2", "Start +30 Sec" -> "Start, plus 30 seconds". */
fun spoken(label: String): String = label
    .replace(Regex("^number\\s+(\\d)$", RegexOption.IGNORE_CASE), "$1")
    .replace(Regex("\\s*\\+\\s*(\\d+)\\s*sec(onds?)?\\.?", RegexOption.IGNORE_CASE), ", plus $1 seconds")
    .replace(Regex("\\s*\\+\\s*(\\d+)\\s*min(utes?)?\\.?", RegexOption.IGNORE_CASE), ", plus $1 minutes")

/** Warns when keys touch the edge of the picture, which usually means part of the panel is cut off. */
fun framingAdvice(m: PanelMap): String? {
    val e = 0.015f
    val near = linkedMapOf("left" to 0, "right" to 0, "top" to 0, "bottom" to 0)
    for (b in m.buttons) {
        val (y0, x0, y1, x1) = b.box
        if (x0 < e) near["left"] = near["left"]!! + 1
        if (x1 > 1 - e) near["right"] = near["right"]!! + 1
        if (y0 < e) near["top"] = near["top"]!! + 1
        if (y1 > 1 - e) near["bottom"] = near["bottom"]!! + 1
    }
    val sides = near.filter { it.value > 0 }.keys.toList()
    if (sides.isEmpty()) return null
    val move = mapOf("left" to "left", "right" to "right", "top" to "up", "bottom" to "down")
    return "Some buttons touch the ${sides.joinToString(" and ")} edge, so part of the panel may be cut off. " +
        "Move the camera ${sides.joinToString(" and ") { move.getValue(it) }} a little, or step back, and map again."
}
