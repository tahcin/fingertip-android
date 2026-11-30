package tech.tahcin.fingertip

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.tahcin.fingertip.ai.Ai
import tech.tahcin.fingertip.ai.CloudConfig
import tech.tahcin.fingertip.core.Button
import tech.tahcin.fingertip.core.Earcon
import tech.tahcin.fingertip.core.Engine
import tech.tahcin.fingertip.core.EngineEvents
import tech.tahcin.fingertip.core.FingerTracker
import tech.tahcin.fingertip.core.FrameState
import tech.tahcin.fingertip.core.Haptics
import tech.tahcin.fingertip.core.PanelMap
import tech.tahcin.fingertip.core.Sound
import tech.tahcin.fingertip.core.Source
import tech.tahcin.fingertip.core.Speaker

/** Where a result came from. DEVICE_ONLY means no model at all (tracking and speech). */
enum class Badge { ON_DEVICE, IN_CLOUD, DEVICE_ONLY }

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
    val hover: Button? = null,
    val handSeen: Boolean = false,
    val steps: List<Button> = emptyList(),
    val stepIndex: Int = -1,
    val goal: String = "",
    val log: List<LogEntry> = emptyList(),
    val status: String = "",
    val announce: String = "",
)

private fun keys(n: Int) = if (n == 1) "one button" else "$n buttons"

class AppModel(app: Application) : AndroidViewModel(app) {
    val ui = MutableStateFlow(UiState())
    val frame = MutableStateFlow<FrameState?>(null)

    private val prefs = app.getSharedPreferences("fingertip", Context.MODE_PRIVATE)
    val sound = Sound().also { it.start() }
    val speaker = Speaker(app)
    private val haptics = Haptics(app)
    var engine: Engine? = null
        private set
    private var logId = 0

    init {
        watchNetwork(app)
        viewModelScope.launch {
            val name = CloudConfig.load()
            ui.update { it.copy(cloudModel = name) }
        }
        viewModelScope.launch {
            val state = Ai.onDeviceState()
            ui.update { it.copy(nano = state) }
            if (state == "downloadable" || state == "downloading") {
                Ai.prepareOnDevice { p -> ui.update { it.copy(nano = "downloading ($p)") } }
                ui.update { it.copy(nano = "checking") }
                val after = Ai.onDeviceState()
                ui.update { it.copy(nano = after) }
            }
        }
    }

    /** Loads hand tracking off the main thread, then wires the engine. */
    fun startEngine(onReady: (Engine) -> Unit) {
        if (engine != null) {
            onReady(engine!!)
            return
        }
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
                override fun onTaskDone() {
                    ui.update { it.copy(steps = emptyList(), stepIndex = -1) }
                    say("All done.")
                }

                override fun onPanelMoved() {
                    viewModelScope.launch { doMap("The panel moved. Hold still while I map it again.") }
                }

                override fun onFps(fps: Float, detectMs: Float, delegate: String) =
                    ui.update { it.copy(fps = fps.toInt(), delegate = delegate) }
            }
            engine = e
            ui.update { it.copy(ready = true) }
            say("Ready. Point the camera at the panel, then press volume up or the Map button. Volume down lets you say a task.")
            onReady(e)
        }
    }

    fun say(text: String, interrupt: Boolean = true) {
        ui.update { it.copy(announce = text) }
        speaker.speak(text, interrupt)
    }

    private fun addLog(what: String, badge: Badge, ms: Long?, sent: String) {
        ui.update { it.copy(log = (listOf(LogEntry(++logId, what, badge, ms, sent)) + it.log).take(12)) }
    }

    private fun savedMap(): PanelMap? = prefs.getString("lastMap", null)?.let(PanelMap::fromJson)

    fun doMap(reason: String? = null) {
        val e = engine ?: return
        if (ui.value.busy != null) return
        ui.update { it.copy(busy = "map", steps = emptyList(), stepIndex = -1, status = "") }
        e.cancelTask()
        say(reason ?: "Hold the panel still. Reading every button.")
        viewModelScope.launch {
            try {
                val photo = e.snapshot() ?: throw IllegalStateException("No camera frame yet")
                val previous = savedMap()
                val m = Ai.mapPanel(photo, if (!ui.value.online && previous != null) previous.buttons.map { it.label } else null)
                if (m.buttons.isEmpty()) throw IllegalStateException("No buttons found")
                e.setMap(m)
                prefs.edit().putString("lastMap", m.toJson()).apply()
                ui.update { it.copy(map = m) }
                addLog(
                    "Mapped ${keys(m.buttons.size)} on the ${m.name.lowercase()}",
                    m.source.badge(),
                    m.ms,
                    if (m.source == Source.IN_CLOUD) "One photo of the panel" else "Nothing",
                )
                sound.earcon(Earcon.MAPPED)
                say("${m.name}. ${keys(m.buttons.size).replaceFirstChar { it.uppercase() }} found. Slide your finger over the panel.")
            } catch (ex: Exception) {
                Log.w("Fingertip", "map failed", ex)
                sound.earcon(Earcon.ERROR)
                say("I could not read the panel. Move closer, add light, and try again.")
                ui.update { it.copy(status = ex.message ?: ex.javaClass.simpleName) }
            } finally {
                ui.update { it.copy(busy = null) }
            }
        }
    }

    fun setGoal(text: String) = ui.update { it.copy(goal = text) }

    /** Voice commands: "read the display" and "describe" are handled directly; anything else is a task. */
    fun onVoice(text: String) {
        val t = text.lowercase()
        setGoal(text)
        when {
            "display" in t || "screen" in t || t.startsWith("read") -> doRead()
            "describe" in t || "layout" in t -> doDescribe()
            t.startsWith("map") -> doMap()
            else -> runTask(text)
        }
    }

    fun runTask(text: String) {
        val e = engine ?: return
        val m = ui.value.map
        if (m == null) {
            say("Map the panel first. Press volume up.")
            return
        }
        if (text.isBlank() || ui.value.busy != null) return
        ui.update { it.copy(busy = "plan", status = "") }
        viewModelScope.launch {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val plan = Ai.planTask(text.trim(), m)
                addLog(
                    "Planned \"${text.trim()}\"",
                    plan.source.badge(),
                    SystemClock.elapsedRealtime() - t0,
                    if (plan.source == Source.IN_CLOUD) "Your request and the button names" else "Nothing",
                )
                if (plan.steps.isEmpty()) {
                    say(plan.say.ifBlank { "That cannot be done with these buttons." })
                    return@launch
                }
                ui.update { it.copy(steps = plan.steps, stepIndex = 0) }
                e.setTask(plan.steps)
                say("${plan.say} Follow the beeping to ${plan.steps[0].label}.")
            } catch (ex: Exception) {
                Log.w("Fingertip", "plan failed", ex)
                sound.earcon(Earcon.ERROR)
                say("I could not plan that. Try saying it another way.")
                ui.update { it.copy(status = ex.message ?: ex.javaClass.simpleName) }
            } finally {
                ui.update { it.copy(busy = null) }
            }
        }
    }

    fun doDescribe() {
        val m = ui.value.map ?: return say("Map the panel first. Press volume up.")
        if (ui.value.busy != null) return
        ui.update { it.copy(busy = "describe", status = "") }
        viewModelScope.launch {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val d = Ai.describePanel(m)
                addLog(
                    "Described the layout",
                    d.source.badge(),
                    SystemClock.elapsedRealtime() - t0,
                    if (d.source == Source.IN_CLOUD) "Button names and positions" else "Nothing",
                )
                say(d.text)
            } catch (ex: Exception) {
                Log.w("Fingertip", "describe failed", ex)
                sound.earcon(Earcon.ERROR)
                ui.update { it.copy(status = ex.message ?: ex.javaClass.simpleName) }
            } finally {
                ui.update { it.copy(busy = null) }
            }
        }
    }

    fun doRead() {
        val e = engine ?: return
        val m = ui.value.map ?: return say("Map the panel first. Press volume up.")
        if (ui.value.busy != null) return
        val d = m.display ?: return say("I did not find a display on this panel.")
        ui.update { it.copy(busy = "read", status = "") }
        viewModelScope.launch {
            try {
                val pad = 0.02f
                val crop = floatArrayOf(
                    maxOf(0f, d[0] - pad), maxOf(0f, d[1] - pad), minOf(1f, d[2] + pad), minOf(1f, d[3] + pad),
                )
                val img = e.snapshot(crop) ?: throw IllegalStateException("No camera frame yet")
                val r = Ai.readDisplay(img)
                addLog(
                    "Read the display: \"${r.text}\"",
                    r.source.badge(),
                    r.ms,
                    if (r.source == Source.IN_CLOUD) "A crop of the display" else "Nothing",
                )
                say(r.text)
            } catch (ex: Exception) {
                Log.w("Fingertip", "read failed", ex)
                sound.earcon(Earcon.ERROR)
                say("I could not read the display.")
                ui.update { it.copy(status = ex.message ?: ex.javaClass.simpleName) }
            } finally {
                ui.update { it.copy(busy = null) }
            }
        }
    }

    fun cancelTask() {
        engine?.cancelTask()
        ui.update { it.copy(steps = emptyList(), stepIndex = -1) }
        say("Stopped.")
    }

    fun advance() = engine?.advance()

    private fun watchNetwork(app: Application) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        fun current(): Boolean =
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        ui.update { it.copy(online = current()) }
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = ui.update { it.copy(online = true) }
            override fun onLost(network: Network) = ui.update { it.copy(online = current()) }
        })
    }

    override fun onCleared() {
        sound.release()
        speaker.shutdown()
    }
}
