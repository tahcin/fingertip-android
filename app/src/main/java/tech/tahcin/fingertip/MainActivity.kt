package tech.tahcin.fingertip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Size
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import tech.tahcin.fingertip.core.Engine
import tech.tahcin.fingertip.ui.FingertipScreen
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val vm: AppModel by viewModels()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val hasCamera = MutableStateFlow(false)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCamera.value = granted
        if (granted) start() else vm.say("Fingertip needs the camera to see the panel. Allow camera access to continue.")
    }

    private val listen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) vm.onVoice(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hasCamera.value = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        setContent {
            FingertipScreen(
                vm = vm,
                hasCamera = hasCamera,
                onAllowCamera = { askCamera.launch(Manifest.permission.CAMERA) },
                onSpeak = ::startListening,
            )
        }
        if (hasCamera.value) start()
    }

    private fun start() = vm.startEngine { engine -> bindCamera(engine) }

    private fun bindCamera(engine: Engine) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        )
                        .build(),
                )
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { image ->
                val rotation = image.imageInfo.rotationDegrees
                val raw = image.toBitmap()
                image.close()
                // Everything downstream (tracking, mapping, drawing) works on the upright frame, so the
                // panel map and the fingertip share one coordinate space.
                val upright = if (rotation == 0) raw else {
                    val m = Matrix().apply { postRotate(rotation.toFloat()) }
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                }
                engine.onFrame(upright)
            }
            provider.unbindAll()
            provider.bindToLifecycle(this@MainActivity, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startListening() {
        if (vm.ui.value.map == null) {
            vm.say("Map the panel first. Press volume up.")
            return
        }
        vm.speaker.stop()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "What do you want to do?")
        }
        try {
            listen.launch(intent)
        } catch (_: Exception) {
            vm.say("Voice input is not available on this phone. Type the task instead.")
        }
    }

    // Eyes-free controls. Volume up: map the panel, or next step while guiding.
    // Volume down: say a task, or stop while guiding.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!vm.ui.value.ready) return super.onKeyDown(keyCode, event)
        val guiding = vm.ui.value.steps.isNotEmpty()
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.repeatCount == 0) if (guiding) vm.advance() else vm.doMap()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.repeatCount == 0) if (guiding) vm.cancelTask() else startListening()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
