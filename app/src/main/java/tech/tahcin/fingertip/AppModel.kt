package tech.tahcin.fingertip

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.tahcin.fingertip.ai.Ai
import tech.tahcin.fingertip.ai.CloudConfig
import tech.tahcin.fingertip.core.Button
import tech.tahcin.fingertip.core.Check
import tech.tahcin.fingertip.core.Earcon
import tech.tahcin.fingertip.core.Engine
import tech.tahcin.fingertip.core.EngineEvents
import tech.tahcin.fingertip.core.FingerTracker
import tech.tahcin.fingertip.core.FrameState
import tech.tahcin.fingertip.core.Haptics
import tech.tahcin.fingertip.core.Intent
import tech.tahcin.fingertip.core.Listener
import tech.tahcin.fingertip.core.PanelMap
import tech.tahcin.fingertip.core.Sound
import tech.tahcin.fingertip.core.Source
import tech.tahcin.fingertip.core.Speaker
import tech.tahcin.fingertip.core.Alignment
import tech.tahcin.fingertip.core.align
import tech.tahcin.fingertip.core.alignAcrossDevices
import tech.tahcin.fingertip.core.spoken
import tech.tahcin.fingertip.core.checkPlan
import tech.tahcin.fingertip.core.decodeGray
import tech.tahcin.fingertip.core.encodeGray
import tech.tahcin.fingertip.core.framingAdvice
import tech.tahcin.fingertip.core.grayFrom
import tech.tahcin.fingertip.core.matchKey
import tech.tahcin.fingertip.core.moveBox
import tech.tahcin.fingertip.core.parseDuration
import tech.tahcin.fingertip.core.quickIntent
import tech.tahcin.fingertip.core.rulePlan
import tech.tahcin.fingertip.data.SavedPanel
import tech.tahcin.fingertip.data.Store
import kotlin.math.roundToInt

/** Where a result came from. RULES = code on the phone; DEVICE_ONLY = no model at all (tracking, speech). */
enum class Badge { ON_DEVICE, IN_CLOUD, RULES, DEVICE_ONLY }

fun Source.badge() = if (this == Source.ON_DEVICE) Badge.ON_DEVICE else Badge.IN_CLOUD

data class LogEntry(val id: Int, val what: String, val badge: Badge, val ms: Long?, val sent: String)

data class UiState(
    val ready: Boolean = false,
    val online: Boolean = true,
    val nano: String = "checking",
    val cloudModel: String = CloudConfig.DEFAULT_CLOUD_MODEL,
    val fps: Int = 0,
    val delegate: String = "",
    val map: PanelMap? = null,
    val busy: String? = null,
    val listening: Boolean = false,
    val hover: Button? = null,
    val handSeen: Boolean = false,
    val steps: List<Button> = emptyList(),
    val stepIndex: Int = -1,
    val goal: String = "",
    val heard: String = "",
    val caption: String = "",
    val log: List<LogEntry> = emptyList(),
    val status: String = "",
    val shareCode: String? = null,
    val canShare: Boolean = false,
    val lost: Boolean = false,
)

const val HELP =
    "You can say: map this panel. Where is Start. Reheat for two minutes. What does the display say. Describe the panel. List the buttons. Help me put bump dots on the keys. Or stop."

private fun keys(n: Int) = if (n == 1) "one key" else "$n keys"

class AppModel(app: Application) : AndroidViewModel(app) {
    val ui = MutableStateFlow(UiState())
    val frame = MutableStateFlow<FrameState?>(null)

    private val store = Store(app)
    val sound = Sound().also { it.start() }
    val speaker = Speaker(app)
    private val haptics = Haptics(app)
    private val listener = Listener(app)
    var engine: Engine? = null
        private set
    private var logId = 0
    private var lastSaid = ""
    private var currentSaved: SavedPanel? = null
    @Volatile private var reading = false

    init {
        watchNetwork(app)
        viewModelScope.launch {
            val name = CloudConfig.load()
            ui.update { it.copy(cloudModel = name) }
        }
        viewModelScope.launch {
            val state = Ai.onDeviceState()
            ui.update { it.copy(nano = state) }
            if (state == "available") Ai.warmUpOnDevice()
            if (state == "downloadable" || state == "downloading") {
                Ai.prepareOnDevice { p -> ui.update { it.copy(nano = "downloading ($p)") } }
                ui.update { it.copy(nano = "checking") }
                ui.update { it.copy(nano = Ai.onDeviceState()) }
            }
        }
    }

    // ---------- Engine ----------

    /** Loads hand tracking off the main thread, then wires the engine. */
    fun startEngine(onReady: (Engine) -> Unit) {
        engine?.let { return onReady(it) }
        viewModelScope.launch {
            say("Starting the camera.")
            val tracker = withContext(Dispatchers.Default) { FingerTracker(getApplication()) }
            val e = Engine(tracker, sound, speaker, haptics)
            e.events = object : EngineEvents {
                override fun onFrame(state: FrameState) {
                    frame.value = state
                    val seen = state.reading != null
                    if (seen != ui.value.handSeen) ui.update { it.copy(handSeen = seen) }
                }

                override fun onButton(b: Button?) = ui.update { it.copy(hover = b) }
                override fun onStepReached(index: Int) = ui.update { it.copy(stepIndex = index) }
                override fun onPressed(button: Button, index: Int) {
                    // After each key press in a task, the display is read so the person knows the press landed.
                    val total = e.steps.size
                    if (index < total - 1) viewModelScope.launch { delay(700); readDisplay("Display: ") }
                }

                override fun onTaskDone() {
                    ui.update { it.copy(steps = emptyList(), stepIndex = -1) }
                    viewModelScope.launch { delay(900); readDisplay("All done. The display shows: ") }
                }

                override fun onLost(lost: Boolean) {
                    ui.update { it.copy(lost = lost, hover = null) }
                    if (lost) {
                        sound.earcon(Earcon.EDGE)
                        say("I have lost the panel. Point the camera back at it. I will not name keys until I can see it again.")
                    } else {
                        sound.earcon(Earcon.MAPPED)
                        say("Panel found again.")
                    }
                }

                override fun onSpeak(text: String) = ui.update { it.copy(caption = text) }

                override fun onFps(fps: Float, detectMs: Float, delegate: String) =
                    ui.update { it.copy(fps = fps.roundToInt(), delegate = delegate) }
            }
            engine = e
            ui.update { it.copy(ready = true) }
            say("Fingertip is ready. Point the camera at the panel, press Talk, and say: map this.")
            onReady(e)
            // Zero taps for a panel seen before: recognise it as soon as the camera is on, on the device.
            var waited = 0
            while (e.latestFrame == null && waited < 30_000) { delay(250); waited += 250 }
            delay(1000) // let auto exposure settle
            if (ui.value.map == null && ui.value.busy == null) withProgress("map") { recognise() }
        }
    }

    // ---------- Speech out ----------

    /** Everything Fingertip says goes through here: spoken aloud and captioned on screen. */
    fun say(text: String, interrupt: Boolean = true) {
        lastSaid = text
        Log.i("Fingertip", "say: $text")
        ui.update { it.copy(caption = text) }
        speaker.speak(text, interrupt)
    }

    private fun addLog(what: String, badge: Badge, ms: Long?, sent: String) {
        Log.i("Fingertip", "[$badge${ms?.let { " ${it}ms" } ?: ""}] $what | sent: $sent")
        ui.update { it.copy(log = (listOf(LogEntry(++logId, what, badge, ms, sent)) + it.log).take(14)) }
    }

    /** A soft tick every 1.5 s while a model is thinking, so a blind user knows it has not frozen. */
    private suspend fun <T> withProgress(label: String, fn: suspend () -> T): T {
        ui.update { it.copy(busy = label) }
        val ticker = viewModelScope.launch {
            while (isActive) {
                delay(1500)
                sound.earcon(Earcon.ENTER)
            }
        }
        try {
            return fn()
        } finally {
            ticker.cancel()
            ui.update { it.copy(busy = null) }
        }
    }

    private fun fail(ex: Exception, spoken: String?) {
        Log.w("Fingertip", "failed", ex)
        sound.earcon(Earcon.ERROR)
        if (spoken != null) say(spoken)
        ui.update { it.copy(status = ex.message ?: ex.javaClass.simpleName) }
    }

    // ---------- Map ----------

    private fun resetTask() {
        engine?.cancelTask()
        ui.update { it.copy(steps = emptyList(), stepIndex = -1) }
    }

    fun doMap(reason: String? = null) {
        val e = engine ?: return
        if (ui.value.busy != null) return
        resetTask()
        ui.update { it.copy(status = "") }
        viewModelScope.launch {
            // First look for a panel mapped before. Recognising it runs on the phone, with no model and no internet.
            if (reason == null && withProgress("map") { recognise() }) return@launch
            say(reason ?: "Hold the camera still. Reading every key.")
            try {
                val photo = e.snapshot() ?: throw IllegalStateException("No camera frame yet")
                val previous = store.listLocal().firstOrNull()
                val known = if (!ui.value.online && previous != null) previous.map.buttons.map { it.label } else null
                val m = withProgress("map") { Ai.mapPanel(photo, known) }
                if (m.buttons.isEmpty()) throw IllegalStateException("No buttons found")
                e.setMap(m)
                ui.update { it.copy(map = m, shareCode = null) }
                val existing = store.listLocal().firstOrNull { it.name == m.name && System.currentTimeMillis() - it.savedAt < 6 * 3600 * 1000L }
                val ref = withContext(Dispatchers.Default) { encodeGray(grayFrom(photo)) }
                val panel = SavedPanel(existing?.id ?: "p${System.currentTimeMillis()}", m.name, m, ref, System.currentTimeMillis())
                currentSaved = panel
                ui.update { it.copy(canShare = true) }
                launch { store.savePanel(panel) }
                addLog(
                    "Mapped ${keys(m.buttons.size)} on the ${m.name.lowercase()}",
                    m.source.badge(), m.ms,
                    if (m.source == Source.IN_CLOUD) "One photo of the panel" else "Nothing",
                )
                sound.earcon(Earcon.MAPPED)
                val advice = framingAdvice(m)
                say("${m.name}, ${keys(m.buttons.size)}. ${advice ?: "Hover a finger just above the panel, and I will name each key. Say what you want to do, or ask where a key is."}")
            } catch (ex: Exception) {
                fail(ex, "I could not read the panel. Move a little closer, add light, and try again.")
            }
        }
    }

    // ---------- Tasks ----------

    private fun guideTo(steps: List<Button>, intro: String) {
        val e = engine ?: return
        if (steps.isEmpty()) return
        val labelling = intro.startsWith("Let's mark")
        if (!labelling) e.dwellPrompt = { label -> "On $label. Press it now." }
        ui.update { it.copy(steps = steps, stepIndex = 0, hover = null) }
        e.setTask(steps)
        val more = if (Regex("start", RegexOption.IGNORE_CASE).containsMatchIn(steps.last().label) || labelling) ""
        else " After that, the display may ask for more, like a weight or a size. Ask me what the display says."
        say("$intro$more Follow the beeping to ${spoken(steps[0].label)}. Faster beeps mean closer.".trim())
    }

    private fun pressList(steps: List<Button>) = "Here is how: press ${steps.joinToString(", then ") { spoken(it.label) }}."

    /** Bump-dot mode: guides the finger to the keys people use most, so they can be marked for good. */
    fun labelKeys() {
        val m = ui.value.map ?: return say("First point the camera at the panel and say: map this.")
        val e = engine ?: return
        fun pick(re: String) = m.buttons.firstOrNull { Regex(re, RegexOption.IGNORE_CASE).containsMatchIn(it.label) }
        val keys = listOfNotNull(
            m.buttons.firstOrNull { Regex("^(number\\s*)?5$", RegexOption.IGNORE_CASE).matches(it.label.trim()) },
            pick("start"),
            pick("stop|cancel|clear"),
            pick("\\+\\s*30|plus 30|express|quick"),
        ).distinct()
        if (keys.isEmpty()) return say("I could not find the usual keys on this panel. Ask me where a key is instead.")
        e.dwellPrompt = { label -> "On $label. Put a bump dot here, then lift your finger away." }
        addLog("Bump-dot mode: ${keys.joinToString(", ") { it.label }}", Badge.RULES, null, "Nothing")
        guideTo(
            keys,
            "Let's mark the keys you will use most: ${keys.joinToString(", ") { spoken(it.label) }}. The 5 key is the centre of the number pad, so a dot there lets you find every number by touch.",
        )
    }

    fun runTask(text: String, cloudOnly: Boolean = false) {
        val m = ui.value.map ?: return say("First point the camera at the panel and say: map this.")
        val g = text.trim()
        if (g.isEmpty() || ui.value.busy != null) return
        ui.update { it.copy(goal = g, status = "") }
        // Timed cooking has one right answer, so code builds it instantly. Open-ended tasks go to Gemini Nano.
        if (parseDuration(g) != null) {
            rulePlan(g, m.buttons)?.let { rp ->
                addLog("Planned \"$g\" from rules: ${rp.joinToString(", ") { it.label }}", Badge.RULES, 0, "Nothing")
                return guideTo(rp, pressList(rp))
            }
        }
        say(if (cloudOnly) "Checking with cloud Gemini." else "Planning on your device.")
        viewModelScope.launch {
            try {
                val t0 = SystemClock.elapsedRealtime()
                var plan = withProgress("plan") { Ai.planTask(g, m, cloudOnly && ui.value.online) }
                var check = checkPlan(g, plan.steps)
                addLog(
                    "Planned \"$g\": ${plan.steps.joinToString(", ") { it.label }.ifEmpty { "no keys" }}" +
                        if (check.ok) "" else " (failed the check: ${check.problems.joinToString("; ")})",
                    plan.source.badge(), SystemClock.elapsedRealtime() - t0,
                    if (plan.source == Source.IN_CLOUD) "Your request and the key names" else "Nothing",
                )
                if (!check.ok && ui.value.online && !cloudOnly) {
                    val t1 = SystemClock.elapsedRealtime()
                    plan = withProgress("plan") { Ai.planTask(g, m, cloud = true) }
                    check = checkPlan(g, plan.steps)
                    addLog(
                        "Asked cloud Gemini instead: ${plan.steps.joinToString(", ") { it.label }}" + if (check.ok) "" else " (also failed the check)",
                        Badge.IN_CLOUD, SystemClock.elapsedRealtime() - t1, "Your request and the key names",
                    )
                }
                if (!check.ok) {
                    rulePlan(g, m.buttons)?.let { rp ->
                        plan = Ai.Plan(rp, pressList(rp), Source.ON_DEVICE)
                        addLog("Built the plan from rules: ${rp.joinToString(", ") { it.label }}", Badge.RULES, null, "Nothing")
                        check = Check(true, emptyList())
                    }
                }
                if (!check.ok || plan.steps.isEmpty()) {
                    say(if (plan.say.isNotBlank() && plan.steps.isEmpty()) plan.say else "I am not sure how to do that safely on this panel. Try saying it another way.")
                    return@launch
                }
                guideTo(plan.steps, plan.say.ifBlank { pressList(plan.steps) })
            } catch (ex: Exception) {
                fail(ex, "I could not plan that. Try saying it another way.")
            }
        }
    }

    fun doDescribe() {
        val m = ui.value.map ?: return say("First point the camera at the panel and say: map this.")
        if (ui.value.busy != null) return
        viewModelScope.launch {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val d = withProgress("describe") { Ai.describePanel(m) }
                addLog("Described the layout", d.source.badge(), SystemClock.elapsedRealtime() - t0,
                    if (d.source == Source.IN_CLOUD) "Key names and positions" else "Nothing")
                say(d.text)
            } catch (ex: Exception) {
                fail(ex, null)
            }
        }
    }

    fun doRead() = viewModelScope.launch { readDisplay("") }

    private suspend fun readDisplay(prefix: String) {
        val e = engine ?: return
        val m = e.map ?: ui.value.map ?: return
        val d = m.display
        if (d == null) {
            if (prefix.isEmpty()) say("I did not find a display on this panel.")
            return
        }
        if (reading) return
        reading = true
        try {
            val crop = floatArrayOf(maxOf(0f, d[0] - 0.02f), maxOf(0f, d[1] - 0.02f), minOf(1f, d[2] + 0.02f), minOf(1f, d[3] + 0.02f))
            val img = e.snapshot(crop) ?: return
            val r = Ai.readDisplay(img)
            addLog("Read the display: \"${r.text}\"", r.source.badge(), r.ms, if (r.source == Source.IN_CLOUD) "A crop of the display" else "Nothing")
            say("$prefix${r.text}", interrupt = prefix.isEmpty())
        } catch (ex: Exception) {
            fail(ex, null)
        } finally {
            reading = false
        }
    }

    fun stop() {
        resetTask()
        speaker.stop()
        say("Stopped.")
    }

    fun advance() = engine?.advance()

    private fun listKeys(m: PanelMap) = say("The keys are: ${m.buttons.joinToString(", ") { it.label }}.")

    // ---------- Voice ----------

    fun setGoal(text: String) = ui.update { it.copy(goal = text) }

    /** Talk: listen once, then handle what was said. Pressing again while listening stops listening. */
    fun talk() {
        if (listener.listening) return listener.stop()
        if (!listener.supported) return say("Voice input is not available on this phone. Type what you want instead.")
        speaker.stop()
        sound.earcon(Earcon.ENTER)
        ui.update { it.copy(listening = true) }
        listener.listen { r ->
            ui.update { it.copy(listening = false) }
            val text = r.text
            if (!text.isNullOrBlank()) {
                addLog(
                    "Heard \"$text\"", if (r.onDevice) Badge.DEVICE_ONLY else Badge.IN_CLOUD, null,
                    if (r.onDevice) "Nothing (on-device speech recognition)" else "Your voice, to the phone's speech service (offline when it can)",
                )
                handleUtterance(text)
            } else {
                say("I did not hear anything. Press Talk and try again.")
            }
        }
    }

    /** Handles a spoken or typed command. Obvious commands are matched by code; the rest go to Gemini Nano. */
    fun handleUtterance(text: String) {
        val t = text.lowercase().trim()
        ui.update { it.copy(heard = text) }
        if (t.isEmpty()) return
        val m = ui.value.map
        if (Regex("^(stop|cancel|quiet|pause)\\b").containsMatchIn(t)) return stop()
        if (Regex("^(help|what can i say)").containsMatchIn(t) && !Regex("bump dot|label|mark").containsMatchIn(t)) return say(HELP)
        if (Regex("^(repeat|say (that|it) again|again)\\b").containsMatchIn(t)) return say(lastSaid.ifEmpty { HELP })
        if (m == null && Regex("(map|scan|read|start|look|what.*(front|panel))").containsMatchIn(t)) return doMap()
        if (m == null) return say("First point the camera at the panel and say: map this.")
        quickIntent(text, m.buttons)?.let { q ->
            addLog("Understood \"$text\" as ${q.intent.spoken}${q.key?.let { ": ${it.label}" } ?: ""}", Badge.RULES, 0, "Nothing")
            when (q.intent) {
                Intent.FIND -> return guideTo(listOfNotNull(q.key), if (q.goal != null && q.key != null) "Press ${spoken(q.key.label)}." else "")
                Intent.LABEL -> return labelKeys()
                Intent.GUIDE -> return runTask(q.goal ?: text)
                Intent.MAP -> return doMap()
                Intent.READ_DISPLAY -> { doRead(); return }
                Intent.DESCRIBE -> return doDescribe()
                Intent.LIST -> return listKeys(m)
                Intent.STOP -> return stop()
                Intent.HELP -> return say(HELP)
                Intent.REPEAT -> return say(lastSaid.ifEmpty { HELP })
                else -> Unit
            }
        }
        if (ui.value.busy != null) return
        viewModelScope.launch {
            try {
                val u = withProgress("understand") { Ai.understand(text, m.buttons.map { it.label }, m.name) }
                addLog(
                    "Understood \"$text\" as ${u.intent.spoken}${u.key?.let { ": $it" } ?: ""}", u.source.badge(), u.ms,
                    if (u.source == Source.IN_CLOUD) "What you said and the key names" else "Nothing",
                )
                when (u.intent) {
                    Intent.MAP -> doMap()
                    Intent.FIND -> {
                        val key = u.key?.let { k -> m.buttons.firstOrNull { it.label == k } ?: matchKey(k, m.buttons) }
                        if (key == null) say("I could not find that key on this panel.") else guideTo(listOf(key), "")
                    }
                    Intent.GUIDE -> {
                        // The model planned in the same call. Code checks the plan; a failed check goes to the cloud.
                        val proposed = u.steps.mapNotNull { l -> m.buttons.firstOrNull { it.label == l } ?: matchKey(l, m.buttons) }
                        val check = checkPlan(u.goal, proposed)
                        if (proposed.isNotEmpty() && check.ok) {
                            guideTo(proposed, u.say.ifBlank { pressList(proposed) })
                        } else {
                            addLog(
                                "${if (u.source == Source.ON_DEVICE) "Nano's" else "The"} plan (${proposed.joinToString(", ") { it.label }.ifEmpty { "none" }}) failed the check" +
                                    if (check.problems.isNotEmpty()) ": ${check.problems.joinToString("; ")}" else "",
                                Badge.RULES, null, "Nothing",
                            )
                            runTask(u.goal, cloudOnly = true)
                        }
                    }
                    Intent.READ_DISPLAY -> readDisplay("")
                    Intent.DESCRIBE -> doDescribe()
                    Intent.LIST -> listKeys(m)
                    Intent.STOP -> stop()
                    Intent.REPEAT -> say(lastSaid)
                    Intent.HELP -> say(HELP)
                    Intent.LABEL -> labelKeys()
                    Intent.UNKNOWN -> say("Sorry, I did not get that. $HELP")
                }
            } catch (ex: Exception) {
                fail(ex, "Sorry, something went wrong. Try again.")
            }
        }
    }

    // ---------- Saved and shared panels ----------

    /** Looks for a saved panel in the camera view, on the phone. Returns true if one was found and loaded. */
    private suspend fun recognise(): Boolean {
        val e = engine ?: return false
        val frameNow = e.latestFrame ?: return false
        val list = store.listLocal().take(8)
        if (list.isEmpty()) return false
        val t0 = SystemClock.elapsedRealtime()
        val best = withContext(Dispatchers.Default) {
            val cur = grayFrom(frameNow)
            // The quick same-device match for every saved panel, then the wider cross-device search for the two best.
            val plain = list.map { p -> p to align(decodeGray(p.ref), cur) }.sortedByDescending { it.second.confidence }
            if (plain.first().second.confidence >= 0.6) plain.first()
            else plain.take(2).map { (p, _) -> p to alignAcrossDevices(decodeGray(p.ref), cur) }.maxByOrNull { it.second.confidence }
        } ?: return false
        Log.i("Fingertip", "recognise: best ${best.first.name} ${best.second.confidence}")
        if (best.second.confidence < 0.6) return false
        useSaved(best.first, best.second, SystemClock.elapsedRealtime() - t0)
        return true
    }

    private suspend fun useSaved(p: SavedPanel, known: Alignment? = null, knownMs: Long = 0) {
        val e = engine ?: return
        val frameNow = e.latestFrame ?: return say("The camera is not ready yet.")
        val t0 = SystemClock.elapsedRealtime() - knownMs
        val a = known ?: withContext(Dispatchers.Default) { alignAcrossDevices(decodeGray(p.ref), grayFrom(frameNow)) }
        val moved = PanelMap(
            p.map.name,
            p.map.buttons.map { Button(it.id, it.label, moveBox(it.box, a)) },
            p.map.display?.let { moveBox(it, a) },
            p.map.source, p.map.ms, p.map.createdAt,
        )
        resetTask()
        e.setMap(moved)
        currentSaved = p
        ui.update { it.copy(map = moved, shareCode = null, canShare = true) }
        val pct = (a.confidence * 100).roundToInt()
        addLog("Found the saved ${p.name.lowercase()} (${keys(p.map.buttons.size)}) in the camera view (match $pct%)", Badge.DEVICE_ONLY, SystemClock.elapsedRealtime() - t0, "Nothing")
        if (a.confidence < 0.3) say("I loaded your ${p.name}, but I cannot see it clearly. Point the camera at it, or map it again.")
        else say("${p.name} loaded from your saved panels, no internet needed. Hover a finger just above it.")
    }

    fun loadCode(code: String) {
        viewModelScope.launch {
            try {
                val p = withProgress("load") { store.loadShared(code) } ?: return@launch say("No panel has that code, or it has expired.")
                useSaved(p)
            } catch (ex: Exception) {
                fail(ex, "Loading a shared panel needs an internet connection.")
            }
        }
    }

    fun share() {
        val p = currentSaved ?: return
        viewModelScope.launch {
            try {
                val code = store.sharePanel(p) ?: throw IllegalStateException("Not signed in")
                ui.update { it.copy(shareCode = code) }
                say("Share code ${code.toList().joinToString(" ")}. Type it into Fingertip on another device within a day.")
            } catch (ex: Exception) {
                fail(ex, "Sharing needs an internet connection.")
            }
        }
    }

    private fun watchNetwork(app: Application) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        fun current(): Boolean =
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        ui.update { it.copy(online = current()) }
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = ui.update { it.copy(online = true) }
            override fun onLost(network: Network) = ui.update { it.copy(online = false) }
        })
    }

    override fun onCleared() {
        listener.destroy()
        sound.release()
        speaker.shutdown()
    }
}
