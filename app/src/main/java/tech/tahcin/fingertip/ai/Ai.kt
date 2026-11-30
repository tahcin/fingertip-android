// All model calls in Fingertip go through Firebase AI Logic hybrid inference.
//
// Which side runs each job, and why (the same policy as the web app):
//   mapPanel     PREFER_IN_CLOUD   Finding every key and its exact box is the hardest vision job, so the
//                                  bigger cloud model does it once per appliance. With no network, Gemini Nano
//                                  maps on-device instead, guided by the labels the cloud found last time.
//   planTask     PREFER_ON_DEVICE  "Reheat for two minutes" becomes a list of keys to press. Small and private.
//   readDisplay  PREFER_ON_DEVICE  Reads the panel's display after each press. Runs many times, so local is
//                                  faster, free and keeps the camera image of the user's home on the phone.
//   describe     PREFER_ON_DEVICE  A spoken overview of the layout.
// The live loop (finger tracking, hit testing, speech) never calls a model at all.
package tech.tahcin.fingertip.ai

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.firebase.Firebase
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.InferenceMode
import com.google.firebase.ai.InferenceSource
import com.google.firebase.ai.OnDeviceConfig
import com.google.firebase.ai.ai
import com.google.firebase.ai.ondevice.FirebaseAIOnDevice
import com.google.firebase.ai.ondevice.OnDeviceModelStatus
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import org.json.JSONArray
import org.json.JSONObject
import tech.tahcin.fingertip.core.Button
import tech.tahcin.fingertip.core.Intent
import tech.tahcin.fingertip.core.matchKey
import tech.tahcin.fingertip.core.PanelMap
import tech.tahcin.fingertip.core.Source
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val MAP_PROMPT = """This is a photo of an appliance control panel. A blind person will slide a finger over it and hear the name of the button under their fingertip, so accurate positions matter more than anything else.
Step 1: give the box of the display (screen) as display_box_2d, if there is one.
Step 2: find every pressable button or touch key, including keys printed on a flat membrane or glass panel, every key of a numeric keypad, and small round or icon-only buttons near the edges. Skip dials, knobs, indicator lights and decorative text.
For each key give:
- label: the name a user would know it by, in English (translate if needed). Use the printed text; for a digit say "Number 5"; for an icon or symbol say what it does, for example "Start", "Power", "Door open", "Temperature up".
- box_2d: [ymin, xmin, ymax, xmax] normalised to 0-1000, covering the area a fingertip presses for that key. For a raised or round button, box the button itself, not the caption printed beside it. For a flat printed key, box the whole printed key shape including the text inside it.
Look carefully at the exact position of each key in the photo; boxes must line up with the keys and must not overlap.
Return one entry per physical key, in reading order (top to bottom, then left to right). Also give panel_name, a short description of the appliance."""

// On Android the on-device model cannot take a manual JSON schema (the web app passes one as a
// responseConstraint), so the expected shape is also spelled out in the prompt. The cloud side still
// gets a real responseSchema.
private const val MAP_SHAPE =
    """
Answer with JSON only, in this shape: {"panel_name": "...", "display_box_2d": [ymin, xmin, ymax, xmax], "buttons": [{"label": "...", "box_2d": [ymin, xmin, ymax, xmax]}]}"""
private const val PLAN_SHAPE = """
Answer with JSON only, in this shape: {"steps": ["key name", "..."], "say": "..."}"""

private fun hintPrompt(labels: List<String>) =
    "$MAP_PROMPT\nThis panel was mapped before and has these keys: ${labels.joinToString("; ")}. Find each of them."

class AiError(message: String, cause: Throwable? = null) : Exception(message, cause)

@OptIn(PublicPreviewAPI::class)
object Ai {
    private val ai: FirebaseAI by lazy { Firebase.ai(backend = GenerativeBackend.googleAI()) }
    private val cache = HashMap<String, GenerativeModel>()

    private val mapCloudSchema = Schema.obj(
        properties = mapOf(
            "panel_name" to Schema.string(),
            "display_box_2d" to Schema.array(Schema.integer()),
            "buttons" to Schema.array(
                Schema.obj(mapOf("label" to Schema.string(), "box_2d" to Schema.array(Schema.integer()))),
            ),
        ),
        optionalProperties = listOf("display_box_2d"),
    )

    fun resetModels() = synchronized(cache) { cache.clear() }

    private fun model(key: String, make: () -> GenerativeModel): GenerativeModel =
        synchronized(cache) { cache.getOrPut(key, make) }

    private fun mapper(cloudModel: String) = model("map:$cloudModel") {
        ai.generativeModel(
            modelName = cloudModel,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = mapCloudSchema
                temperature = 0f
            },
            onDeviceConfig = OnDeviceConfig(mode = InferenceMode.PREFER_IN_CLOUD, temperature = 0f),
        )
    }

    private fun local(key: String, json: Boolean, schema: Schema? = null) = model(key) {
        ai.generativeModel(
            modelName = CloudConfig.LIGHT_CLOUD_MODEL,
            generationConfig = if (json) generationConfig {
                responseMimeType = "application/json"
                if (schema != null) responseSchema = schema
            } else null,
            onDeviceConfig = OnDeviceConfig(mode = InferenceMode.PREFER_ON_DEVICE),
        )
    }

    // ---------- Gemini Nano status ----------

    /** "available", "downloadable", "downloading" or "unavailable". */
    suspend fun onDeviceState(): String = try {
        when (FirebaseAIOnDevice.checkStatus()) {
            OnDeviceModelStatus.AVAILABLE -> "available"
            OnDeviceModelStatus.DOWNLOADABLE -> "downloadable"
            OnDeviceModelStatus.DOWNLOADING -> "downloading"
            else -> "unavailable"
        }
    } catch (_: Throwable) {
        "unavailable"
    }

    /** Starts the Gemini Nano download on phones that support it. */
    suspend fun prepareOnDevice(onProgress: (String) -> Unit) {
        try {
            FirebaseAIOnDevice.download().collect { s -> onProgress(s.javaClass.simpleName) }
        } catch (_: Throwable) {
            // Not supported on this phone; the cloud path keeps working.
        }
    }

    // ---------- Jobs ----------

    private fun sourceOf(r: GenerateContentResponse): Source =
        if (r.inferenceSource == InferenceSource.ON_DEVICE) Source.ON_DEVICE else Source.IN_CLOUD

    suspend fun mapPanel(photo: Bitmap, knownLabels: List<String>? = null): PanelMap {
        val t0 = SystemClock.elapsedRealtime()
        val prompt = (if (!knownLabels.isNullOrEmpty()) hintPrompt(knownLabels) else MAP_PROMPT) + MAP_SHAPE
        val img = scaled(photo, 1024)
        val request = content {
            image(img)
            text(prompt)
        }
        val primary = CloudConfig.cloudModelName
        val r = try {
            mapper(primary).generateContent(request)
        } catch (e: Exception) {
            // The Remote Config model may be unavailable or overloaded; try the light model once.
            if (primary == CloudConfig.FALLBACK_CLOUD_MODEL) throw e
            mapper(CloudConfig.FALLBACK_CLOUD_MODEL).generateContent(request)
        }
        val out = parse(r.text ?: throw AiError("Empty answer"))
        val seen = HashMap<String, Int>()
        val buttons = ArrayList<Button>()
        val arr = out.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val bx = toBox(b.optJSONArray("box_2d")) ?: continue
            val label = b.optString("label").trim()
            if (label.isEmpty()) continue
            val n = (seen[label] ?: 0) + 1
            seen[label] = n
            buttons += Button(id = "$label#$n", label = if (n > 1) "$label $n" else label, box = bx)
        }
        return PanelMap(
            name = out.optString("panel_name").ifBlank { "Control panel" },
            buttons = buttons,
            display = toBox(out.optJSONArray("display_box_2d")),
            source = sourceOf(r),
            ms = SystemClock.elapsedRealtime() - t0,
            createdAt = System.currentTimeMillis(),
        )
    }

    data class Plan(val steps: List<Button>, val say: String, val source: Source)

    private const val PLAN_RULES = """How appliances usually work:
- To cook or run for a set time on a microwave, type the time on the number keys (2 minutes = 2, 0, 0; 90 seconds = 1, 3, 0 or 9, 0) and then press Start. If there is a key named like "Time cook", "Cook time" or "Timer", press it first.
- Use preset keys (Popcorn, Defrost, Auto cook, Beverage) only when the person asks for that food or function.
- Use "Plus 30 seconds" or "Express" keys only when the person asks for 30 second steps or a quick start.
- To stop or cancel, press the Stop or Cancel key."""

    /** Hybrid JSON model (Nano first, Remote Config cloud model as fallback), cached so Nano stays warm. */
    private fun hybridJson(key: String) = model("$key:${CloudConfig.cloudModelName}") {
        ai.generativeModel(
            modelName = CloudConfig.cloudModelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                temperature = 0f
            },
            onDeviceConfig = OnDeviceConfig(mode = InferenceMode.PREFER_ON_DEVICE, temperature = 0f),
        )
    }

    private fun resolve(labels: List<String>, map: PanelMap) =
        labels.mapNotNull { l -> map.buttons.firstOrNull { it.label == l } ?: matchKey(l, map.buttons) }

    /**
     * [cloud] = true is the escalation path after a plan fails the code check: ONLY_IN_CLOUD with the key
     * names as an enum schema, so the cloud model cannot invent a key.
     */
    suspend fun planTask(goal: String, map: PanelMap, cloud: Boolean = false): Plan {
        val labels = map.buttons.map { it.label }
        val m = if (cloud) {
            model("plan-cloud:${map.createdAt}:${CloudConfig.cloudModelName}") {
                ai.generativeModel(
                    modelName = CloudConfig.cloudModelName,
                    generationConfig = generationConfig {
                        responseMimeType = "application/json"
                        temperature = 0f
                        responseSchema = Schema.obj(mapOf("steps" to Schema.array(Schema.enumeration(labels)), "say" to Schema.string()))
                    },
                    onDeviceConfig = OnDeviceConfig(mode = InferenceMode.ONLY_IN_CLOUD),
                )
            }
        } else {
            hybridJson("plan")
        }
        val r = m.generateContent(
            """A blind person is using a ${map.name}. Its keys are: ${labels.joinToString("; ")}.
They want to: "$goal".
$PLAN_RULES
Return "steps": the keys to press, in order, using only the key names listed. Return "say": one short sentence telling them the plan, for example "Press Time cook, then 2, 0, 0, then Start." If it cannot be done with these keys, return no steps and explain why in "say".$PLAN_SHAPE""",
        )
        val out = parse(r.text ?: throw AiError("Empty answer"))
        val names = out.optJSONArray("steps") ?: JSONArray()
        val steps = resolve((0 until min(names.length(), 12)).map { names.optString(it) }, map)
        return Plan(steps, out.optString("say"), if (cloud) Source.IN_CLOUD else sourceOf(r))
    }

    data class Understood(
        val intent: Intent, val key: String?, val goal: String, val steps: List<String>, val say: String,
        val source: Source, val ms: Long,
    )

    /** Turns what the person said into an action. Runs on Gemini Nano when available; the words stay on the device. */
    suspend fun understand(utterance: String, labels: List<String>, panelName: String = "appliance"): Understood {
        val t0 = SystemClock.elapsedRealtime()
        val r = hybridJson("understand").generateContent(
            """A blind person is talking to Fingertip, an app that reads the buttons of a $panelName through the camera.
${if (labels.isNotEmpty()) "The panel's keys are: ${labels.joinToString("; ")}." else "No panel has been mapped yet."}
They said: "$utterance"
Pick one intent:
- "map": read or scan the panel ("map this", "scan", "what's in front of me", "read the buttons again")
- "find": guide the finger to one key ("where is start", "take me to defrost", "find the 5"); put the key in "key"
- "guide": do a task that needs several keys ("reheat for two minutes", "defrost", "set it to 90 seconds"); put the task in "goal"
- "read_display": read the screen ("what does the display say", "what's on the screen")
- "describe": describe the layout ("what's on this panel", "describe it")
- "list": list all the keys
- "stop": stop or cancel guidance
- "repeat": say that again
- "help": what can I say
- "unknown": anything else
For "guide", also return "steps": the keys to press in order (only listed key names) and "say": one short sentence with the plan. Use preset keys (Popcorn, Defrost, Beverage) only for that food or function; to cook for a time, type the digits then Start; never use the Clock key for cooking.
Return JSON with "intent", "key" (one of the listed keys, or "none"), "goal" (the task in their words, or ""), "steps" (empty unless guide) and "say".""",
        )
        val out = parse(r.text ?: throw AiError("Empty answer"))
        val st = out.optJSONArray("steps") ?: JSONArray()
        val key = out.optString("key").takeIf { it.isNotBlank() && it != "none" }
        return Understood(
            intent = Intent.of(out.optString("intent")),
            key = key,
            goal = out.optString("goal").ifBlank { utterance },
            steps = (0 until st.length()).map { st.optString(it) },
            say = out.optString("say"),
            source = sourceOf(r),
            ms = SystemClock.elapsedRealtime() - t0,
        )
    }

    /** Loads Gemini Nano into memory early so the first real request is quick (supported phones only). */
    suspend fun warmUpOnDevice() {
        try {
            hybridJson("understand").onDeviceExtension?.warmUp()
        } catch (_: Throwable) {
        }
    }

    data class Reading(val text: String, val source: Source, val ms: Long)

    suspend fun readDisplay(crop: Bitmap): Reading {
        val t0 = SystemClock.elapsedRealtime()
        val r = local("display", json = false).generateContent(
            content {
                image(scaled(crop, 640))
                text("This is the display of an appliance. Say exactly what it shows, in a few words, for a blind person (for example \"2 minutes 0 seconds\" or \"Power level 8\"). If it is blank, say \"The display is blank\".")
            },
        )
        return Reading((r.text ?: "").trim(), sourceOf(r), SystemClock.elapsedRealtime() - t0)
    }

    data class Description(val text: String, val source: Source)

    suspend fun describePanel(map: PanelMap): Description {
        val rows = map.buttons.joinToString("\n") { b ->
            val cx = ((b.box[1] + b.box[3]) / 2 * 100).roundToInt()
            val cy = ((b.box[0] + b.box[2]) / 2 * 100).roundToInt()
            "${b.label} at $cx% from left, $cy% from top"
        }
        val r = local("describe", json = false).generateContent(
            """Describe this ${map.name} to a blind person in 3 short sentences: how many keys, how they are grouped (rows, a number pad, a column), and where the most important keys are (Start, Stop). Use plain directions like "top left" and "bottom right".
Keys:
$rows""",
        )
        return Description((r.text ?: "").trim(), sourceOf(r))
    }

    // ---------- Helpers ----------

    private fun parse(text: String): JSONObject {
        var t = text.trim().removePrefix("```json").removePrefix("```JSON").removePrefix("```").removeSuffix("```").trim()
        val a = t.indexOf('{')
        val b = t.lastIndexOf('}')
        if (a >= 0 && b > a) t = t.substring(a, b + 1)
        return try {
            JSONObject(t)
        } catch (e: Exception) {
            throw AiError("The model did not return a readable answer", e)
        }
    }

    private fun clamp(v: Double) = min(1.0, max(0.0, v / 1000.0)).toFloat()

    private fun toBox(b: JSONArray?): FloatArray? {
        if (b == null || b.length() != 4) return null
        val a0 = clamp(b.optDouble(0)); val b0 = clamp(b.optDouble(1)); val c0 = clamp(b.optDouble(2)); val d0 = clamp(b.optDouble(3))
        val y0 = min(a0, c0); val y1 = max(a0, c0); val x0 = min(b0, d0); val x1 = max(b0, d0)
        if (y1 - y0 < 0.005f || x1 - x0 < 0.005f) return null
        return floatArrayOf(y0, x0, y1, x1)
    }

    private fun scaled(src: Bitmap, maxSide: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxSide) return src
        val s = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * s).roundToInt(), (src.height * s).roundToInt(), true)
    }
}
