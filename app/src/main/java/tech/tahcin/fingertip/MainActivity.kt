package tech.tahcin.fingertip

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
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

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val granted = res[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        hasCamera.value = granted
        if (granted) start() else vm.say("Fingertip needs the camera to see the panel. Allow camera access to continue.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hasCamera.value = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        setContent {
            FingertipScreen(
                vm = vm,
                hasCamera = hasCamera,
                onAllowCamera = { askPermissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) },
            )
        }
        if (hasCamera.value) {
            start()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                askPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
        }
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

    // Eyes-free controls.
    // Volume up: map the panel, or next step while guiding.
    // Volume down: Talk (hold it, or tap it); a tap while guiding stops the guidance.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!vm.ui.value.ready) return super.onKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.repeatCount == 0) if (vm.ui.value.steps.isNotEmpty()) vm.advance() else vm.doMap()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.repeatCount == 0) event.startTracking()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && vm.ui.value.ready) {
            vm.talk()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && vm.ui.value.ready) {
            if (event.isTracking && !event.isCanceled) {
                if (vm.ui.value.steps.isNotEmpty()) vm.stop() else vm.talk()
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && vm.ui.value.ready) return true
        return super.onKeyUp(keyCode, event)
    }

    // Debug builds only: lets a tester send a command without a microphone, e.g.
    // adb shell am broadcast -a tech.tahcin.fingertip.COMMAND --es text "reheat for two minutes"
    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.getStringExtra("text")?.let(vm::handleUtterance)
            intent.getStringExtra("code")?.let(vm::loadCode)
            if (intent.getBooleanExtra("share", false)) vm.share()
        }
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.DEBUG) {
            ContextCompat.registerReceiver(this, commandReceiver, IntentFilter("tech.tahcin.fingertip.COMMAND"), ContextCompat.RECEIVER_EXPORTED)
        }
    }

    override fun onStop() {
        super.onStop()
        if (BuildConfig.DEBUG) unregisterReceiver(commandReceiver)
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
