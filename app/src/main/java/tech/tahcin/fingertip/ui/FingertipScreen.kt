package tech.tahcin.fingertip.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import tech.tahcin.fingertip.AppModel
import tech.tahcin.fingertip.Badge
import tech.tahcin.fingertip.UiState
import tech.tahcin.fingertip.core.spoken
import kotlin.math.min

// The web app's palette: white, ink, and signal yellow for Talk and the guided target.
private val Bg = Color(0xFFFFFFFF)
private val Surface = Color(0xFFF4F5F7)
private val Line = Color(0xFFD5D8DF)
private val Ink = Color(0xFF0B0D12)
private val Muted = Color(0xFF454B57)
private val Signal = Color(0xFFFFD60A)
private val DeviceFg = Color(0xFF0A5C36)
private val DeviceBg = Color(0xFFE3F3EA)
private val CloudFg = Color(0xFF1E3FAE)
private val CloudBg = Color(0xFFE7ECFD)
private val RulesFg = Color(0xFF5B2A86)
private val RulesBg = Color(0xFFF1EAFA)
private val ErrorFg = Color(0xFFB42318)

@Composable
fun FingertipScreen(vm: AppModel, hasCamera: StateFlow<Boolean>, onAllowCamera: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val camera by hasCamera.collectAsState()
    MaterialTheme(colorScheme = lightColorScheme(primary = Ink, background = Bg, surface = Surface, onSurface = Ink, onBackground = Ink)) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Bg)
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header(ui)
            if (!camera) {
                Welcome(onAllowCamera)
            } else {
                CameraView(vm, ui)
                NowLabel(ui)
                if (ui.steps.isNotEmpty()) Steps(ui, onNext = vm::advance, onStop = vm::stop)
                Controls(vm, ui)
                Ledger(ui)
                Panels(vm, ui)
                if (ui.status.isNotBlank()) Text(ui.status, color = ErrorFg, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun Header(ui: UiState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(Signal).border(2.dp, Ink, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text("Fingertip", color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        }
        val nano = when {
            ui.nano == "available" -> "Gemini Nano ready"
            ui.nano.startsWith("downloading") -> "Gemini Nano downloading"
            ui.nano == "downloadable" -> "Gemini Nano not downloaded"
            ui.nano == "checking" -> "Checking Gemini Nano"
            else -> "No Gemini Nano on this phone, using cloud"
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(if (ui.online) "Online" else "Offline", if (ui.online) DeviceFg else ErrorFg)
            Chip(nano, if (ui.nano == "available") DeviceFg else CloudFg)
            if (ui.ready) Chip("Hand tracking ${ui.fps} fps", Muted)
        }
    }
}

@Composable
private fun Chip(text: String, dot: Color) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).border(1.dp, Line, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(8.dp))
        Text(text, color = Ink, fontSize = 15.sp)
    }
}

@Composable
private fun Welcome(onAllowCamera: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 24.dp)) {
        Text(
            "Hear the button under your finger.",
            color = Ink, fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            "Point your phone at a flat touch panel, like a microwave, washing machine or lift. Fingertip reads every button once, then tells you which one you are touching as you slide your finger across it, even with no internet.",
            color = Muted, fontSize = 18.sp, lineHeight = 26.sp,
        )
        BigButton("Allow camera and start", primary = true, onClick = onAllowCamera)
        Text(
            "The camera feed stays on this phone. Only the one photo you take to map a panel is sent to Gemini in the cloud, and not even that when Gemini Nano can map it on the phone.",
            color = Muted, fontSize = 15.sp, lineHeight = 21.sp,
        )
    }
}

@Composable
private fun CameraView(vm: AppModel, ui: UiState) {
    val state by vm.frame.collectAsState()
    val f = state
    val aspect = if (f != null) f.frame.width.toFloat() / f.frame.height else 3f / 4f
    val described = when {
        !ui.ready -> "Camera starting"
        ui.busy == "map" -> "Reading every button"
        ui.map == null -> "Camera view. No panel mapped yet."
        else -> "Camera view of the ${ui.map.name}, ${ui.map.buttons.size} buttons mapped."
    }
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(18.dp))
            .background(Color.Black)
            .clearAndSetSemantics { contentDescription = described },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val s = f ?: return@Canvas
            val bw = s.frame.width.toFloat()
            val bh = s.frame.height.toFloat()
            val scale = min(size.width / bw, size.height / bh)
            val w = bw * scale
            val h = bh * scale
            val ox = (size.width - w) / 2
            val oy = (size.height - h) / 2
            drawImage(
                s.frame.asImageBitmap(),
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(s.frame.width, s.frame.height),
                dstOffset = IntOffset(ox.toInt(), oy.toInt()),
                dstSize = IntSize(w.toInt(), h.toInt()),
            )
            val m = s.map
            if (m != null) {
                for (b in m.buttons) {
                    val (y0, x0, y1, x1) = b.box
                    val isT = s.target?.id == b.id
                    val isH = s.hover?.id == b.id
                    val tl = Offset(ox + x0 * w, oy + y0 * h)
                    val sz = Size((x1 - x0) * w, (y1 - y0) * h)
                    val color = if (isT) Signal else if (isH) Color(0xFF2EBD6B) else Color.White.copy(alpha = 0.9f)
                    if (isT || isH) {
                        drawRoundRect(color.copy(alpha = 0.28f), tl, sz, CornerRadius(8f))
                        drawRoundRect(Ink, tl, sz, CornerRadius(8f), style = Stroke(9f))
                    }
                    drawRoundRect(color, tl, sz, CornerRadius(8f), style = Stroke(if (isT || isH) 6f else 2.5f))
                }
                m.display?.let { d ->
                    drawRect(
                        Color.White.copy(alpha = 0.9f),
                        Offset(ox + d[1] * w, oy + d[0] * h),
                        Size((d[3] - d[1]) * w, (d[2] - d[0]) * h),
                        style = Stroke(2.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f))),
                    )
                }
            }
            s.reading?.let { r ->
                val c = Offset(ox + r.x * w, oy + r.y * h)
                drawCircle(Signal, 16f, c)
                drawCircle(Color(0xFF1A1A1A), 16f, c, style = Stroke(4f))
            }
        }
        val hint = when {
            ui.busy == "map" -> "Reading every button"
            ui.busy == "load" -> "Loading the shared panel"
            ui.ready && ui.map == null -> "Point the camera at the panel, press Talk, say: map this"
            !ui.ready -> "Starting the camera"
            else -> null
        }
        if (hint != null) {
            Text(
                hint,
                color = Color.White, fontSize = 17.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp)
                    .clip(RoundedCornerShape(10.dp)).background(Ink.copy(alpha = 0.8f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun NowLabel(ui: UiState) {
    val text = if (ui.lost) "Panel lost. Point the camera back at it." else ui.hover?.label?.let(::spoken) ?: when {
        ui.handSeen && ui.map != null -> "Between keys"
        ui.handSeen -> "Finger found"
        ui.map != null -> "Hover a finger just above the panel"
        else -> "Say: map this"
    }
    // Speech already announces keys, so this label is not a live region (TalkBack would say it twice).
    Text(text, color = Ink, fontSize = 32.sp, fontWeight = FontWeight.Bold, lineHeight = 38.sp, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Steps(ui: UiState, onNext: () -> Unit, onStop: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Steps", color = Muted, fontSize = 15.sp, modifier = Modifier.semantics { heading() })
        ui.steps.forEachIndexed { i, s ->
            val state = if (i < ui.stepIndex) "done" else if (i == ui.stepIndex) "now" else "next"
            Row(
                Modifier.semantics(mergeDescendants = true) { contentDescription = "Step ${i + 1}, ${spoken(s.label)}, $state" },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(28.dp).clip(CircleShape).background(if (i == ui.stepIndex) Signal else if (i < ui.stepIndex) DeviceBg else Line),
                    contentAlignment = Alignment.Center,
                ) { Text("${i + 1}", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                Spacer(Modifier.width(10.dp))
                Text(spoken(s.label), color = if (i < ui.stepIndex) Muted else Ink, fontSize = 20.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton("Next step", primary = true, modifier = Modifier.weight(1f), onClick = onNext)
            BigButton("Stop", modifier = Modifier.weight(1f), onClick = onStop)
        }
    }
}

@Composable
private fun Controls(vm: AppModel, ui: UiState) {
    val busy = ui.busy != null
    val mapped = ui.map != null
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (ui.caption.isNotBlank()) {
            Text(
                ui.caption, color = Ink, fontSize = 19.sp, lineHeight = 26.sp,
                // TalkBack users hear the same words from the app's own speech, so this is not a live region.
                modifier = Modifier.fillMaxWidth(),
            )
        }
        BigButton(
            when {
                ui.listening -> "Listening. Tap to stop"
                ui.busy == "understand" -> "Thinking"
                ui.busy == "plan" -> "Planning"
                ui.busy == "map" -> "Reading every key"
                else -> "Talk"
            },
            signal = true, enabled = ui.ready, height = 104, onClick = vm::talk,
        )
        if (ui.heard.isNotBlank()) Text("You said: \"${ui.heard}\"", color = Muted, fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton(if (mapped) "Map again" else "Map", modifier = Modifier.weight(1f), enabled = ui.ready && !busy, onClick = { vm.doMap() })
            BigButton("Read display", modifier = Modifier.weight(1f), enabled = mapped && !busy, onClick = { vm.doRead() })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigButton("Describe", modifier = Modifier.weight(1f), enabled = mapped && !busy, onClick = vm::doDescribe)
            BigButton("Stop", modifier = Modifier.weight(1f), enabled = ui.ready, onClick = vm::stop)
        }
        BigButton("Mark keys with bump dots", enabled = mapped && !busy, onClick = vm::labelKeys)
        OutlinedTextField(
            value = ui.goal,
            onValueChange = vm::setGoal,
            enabled = ui.ready,
            label = { Text("Or type what you want") },
            placeholder = { Text("Reheat for two minutes") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { vm.handleUtterance(ui.goal) }),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Ink, unfocusedTextColor = Ink, focusedBorderColor = Ink, unfocusedBorderColor = Line),
            modifier = Modifier.fillMaxWidth(),
        )
        BigButton("Go", enabled = ui.ready && ui.goal.isNotBlank() && !busy, onClick = { vm.handleUtterance(ui.goal) })
        Text(
            "Eyes-free: hold volume down to talk. Volume up maps the panel, or moves to the next step while guiding. Headphones help.",
            color = Muted, fontSize = 14.sp, lineHeight = 20.sp,
        )
    }
}

@Composable
private fun Panels(vm: AppModel, ui: UiState) {
    var code by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Share a panel", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(
            "A family member can map a panel once on any device and send you a six-digit code. Only the key names, their boxes and a small greyscale outline are shared, never a photo.",
            color = Muted, fontSize = 15.sp, lineHeight = 21.sp,
        )
        BigButton("Share this panel", enabled = ui.canShare && ui.online, onClick = vm::share)
        ui.shareCode?.let {
            Text(
                "Share code $it. Type it into Fingertip on another phone or laptop within a day.",
                color = Ink, fontSize = 18.sp,
                modifier = Modifier.semantics { contentDescription = "Share code ${it.toList().joinToString(" ")}" },
            )
        }
        OutlinedTextField(
            value = code,
            onValueChange = { v -> code = v.filter { it.isDigit() }.take(6) },
            enabled = ui.ready,
            label = { Text("Share code from a family member") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 22.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (code.length == 6) vm.loadCode(code) }),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Ink, unfocusedTextColor = Ink, focusedBorderColor = Ink, unfocusedBorderColor = Line),
            modifier = Modifier.fillMaxWidth(),
        )
        BigButton("Load a share code", enabled = ui.ready && code.length == 6 && ui.busy == null, onClick = { vm.loadCode(code) })
    }
}

@Composable
private fun BigButton(
    text: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    primary: Boolean = false,
    signal: Boolean = false,
    enabled: Boolean = true,
    height: Int = 64,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        border = if (!primary && !signal) androidx.compose.foundation.BorderStroke(2.dp, if (enabled) Ink else Line) else null,
        colors = if (signal) {
            ButtonDefaults.buttonColors(containerColor = Signal, contentColor = Ink, disabledContainerColor = Line, disabledContentColor = Muted)
        } else if (primary) {
            ButtonDefaults.buttonColors(containerColor = Ink, contentColor = Color.White, disabledContainerColor = Line, disabledContentColor = Muted)
        } else {
            ButtonDefaults.buttonColors(containerColor = Bg, contentColor = Ink, disabledContainerColor = Bg, disabledContentColor = Muted.copy(alpha = 0.6f))
        },
        modifier = modifier.heightIn(min = height.dp),
    ) { Text(text, fontSize = if (height > 64) 26.sp else 20.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun SourceBadge(badge: Badge) {
    val (label, colors) = when (badge) {
        Badge.IN_CLOUD -> "Cloud Gemini" to (CloudFg to CloudBg)
        Badge.ON_DEVICE -> "Gemini Nano, on device" to (DeviceFg to DeviceBg)
        Badge.RULES -> "Rules, on device" to (RulesFg to RulesBg)
        Badge.DEVICE_ONLY -> "On device, no model" to (Ink to Color(0xFFE2E5EB))
    }
    val (fg, bg) = colors
    Text(
        label,
        color = fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Composable
private fun Ledger(ui: UiState) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("What ran where", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(
            "Finger tracking, button lookup and speech run on this phone every frame and never call a model. The camera feed stays here." +
                if (ui.map?.source == tech.tahcin.fingertip.core.Source.IN_CLOUD) " The cloud model (${ui.cloudModel}) saw one photo of the panel." else "",
            color = Muted, fontSize = 15.sp, lineHeight = 21.sp,
        )
        LedgerRow(Badge.DEVICE_ONLY, "Live finger tracking and speech", null, "nothing")
        for (e in ui.log) LedgerRow(e.badge, e.what, e.ms, e.sent.replaceFirstChar { it.lowercase() })
    }
}

@Composable
private fun LedgerRow(badge: Badge, what: String, ms: Long?, sent: String) {
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SourceBadge(badge)
        Text(what + (ms?.let { " (%.1f s)".format(it / 1000f) } ?: ""), color = Ink, fontSize = 17.sp)
        Text("Sent: $sent", color = Muted, fontSize = 14.sp)
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}
