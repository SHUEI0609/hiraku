package jp.shapescan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val SLOT_DEGREES = 360.0 / SLOTS
private const val CAPTURE_WINDOW = 8.0 // degrees either side of a slot's direction
private const val MIN_PHOTOS = 6
private const val MIN_TILT = 3.0       // looking down at least this much (degrees)
private const val MAX_TILT = 55.0
private const val STILL = 0.35         // m/s^2 of shake allowed: sharper photos, truer tilt

/** Upright JPEG, long side at most [longSide] px: the Mac works on ~400 px and the upload stays small. */
fun encodePhoto(source: Bitmap, rotationDegrees: Int, longSide: Int = 1024): ByteArray {
    val scale = longSide.toFloat() / maxOf(source.width, source.height)
    val matrix = Matrix().apply {
        if (scale < 1f) postScale(scale, scale)
        postRotate(rotationDegrees.toFloat())
    }
    val upright = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    return ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
}

private fun angleBetween(a: Double, b: Double): Double {
    val d = abs(a - b) % 360.0
    return if (d > 180) 360 - d else d
}

/**
 * The camera. Orbit mode: round the object, a photo per direction. [shot] mode, after the analysis: one photo of
 * the object, on which the Mac stands the solid.
 */
@Composable
fun CameraPanel(state: ScanState, onSend: () -> Unit, modifier: Modifier = Modifier, shot: Boolean = false) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text("撮影にはカメラの許可が必要です", fontSize = 18.sp)
            Button(onClick = { ask.launch(Manifest.permission.CAMERA) }, modifier = Modifier.padding(top = 16.dp)) { Text("カメラを許可") }
        }
        return
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    val main = remember { ContextCompat.getMainExecutor(context) }
    val fourByThree = remember {
        ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1600, 1200), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
    }
    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(fourByThree)
            .build()
    }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torch by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var heading by remember { mutableStateOf<Double?>(null) }
    var tilt by remember { mutableDoubleStateOf(0.0) }
    var still by remember { mutableStateOf(false) }
    val meter = remember { TiltMeter() }

    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().setResolutionSelector(fourByThree).build()
            preview.surfaceProvider = previewView.surfaceProvider
            provider.unbindAll()
            camera = runCatching {
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
            }.getOrNull()
            if (camera == null) message = "カメラを起動できませんでした。他のカメラアプリを閉じて再試行してください。"
        }, main)
        onDispose { if (future.isDone) future.get().unbindAll() }
    }
    DisposableEffect(Unit) { onDispose { worker.shutdown() } }

    LaunchedEffect(camera, torch) {
        camera?.let { if (it.cameraInfo.hasFlashUnit()) it.cameraControl.enableTorch(torch) }
    }

    // Heading round the object from the gyro-based rotation vector (no compass: steel tables don't move it).
    // Tilt and steadiness from the accelerometer.
    DisposableEffect(Unit) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rotationSensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val rotation = FloatArray(9)
        val upright = FloatArray(9)
        val angles = FloatArray(3)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                    meter.update(event.values)
                    tilt = meter.tilt
                    still = meter.shake < STILL
                    return
                }
                SensorManager.getRotationMatrixFromVector(rotation, event.values)
                // Phone upright, back camera looking ahead.
                SensorManager.remapCoordinateSystem(rotation, SensorManager.AXIS_X, SensorManager.AXIS_Z, upright)
                SensorManager.getOrientation(upright, angles)
                val azimuth = Math.toDegrees(angles[0].toDouble())
                val start = state.startHeading ?: azimuth.also { state.startHeading = it }
                heading = ((azimuth - start) % 360.0 + 360.0) % 360.0
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (rotationSensor != null) sensors.registerListener(listener, rotationSensor, SensorManager.SENSOR_DELAY_GAME)
        else message = "回転センサーがありません。「この向きで撮る」で撮影してください。"
        if (accelerometer != null) sensors.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_GAME)
        onDispose { sensors.unregisterListener(listener) }
    }

    fun capture(use: (jpeg: ByteArray, tilt: Double, heading: Double?) -> Unit) {
        if (busy) return
        busy = true
        val tiltAtShutter = tilt
        val headingAtShutter = heading
        imageCapture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val jpeg = runCatching { encodePhoto(image.toBitmap(), image.imageInfo.rotationDegrees) }.getOrNull()
                image.close()
                main.execute {
                    if (jpeg != null) use(jpeg, tiltAtShutter, headingAtShutter) else message = "写真を保存できませんでした。"
                    busy = false
                }
            }

            override fun onError(exception: ImageCaptureException) {
                main.execute {
                    message = "撮影できませんでした: ${exception.message}"
                    busy = false
                }
            }
        })
    }

    val current = heading?.let { (it / SLOT_DEGREES).roundToInt() % SLOTS }
    val tiltOk = tilt in MIN_TILT..MAX_TILT
    val hint = when {
        shot -> when {
            tilt < MIN_TILT -> "カメラを少し下に向けて、物体を見下ろしてください"
            tilt > MAX_TILT -> "真上からではなく、斜め上から撮ってください"
            else -> null
        }
        heading == null -> null
        tilt < MIN_TILT -> "カメラを少し下に向けて、物体を見下ろしてください"
        tilt > MAX_TILT -> "真上からではなく、斜め上から撮ってください"
        !still -> "スマホを止めると撮影します"
        current != null && state.photos[current] != null -> "次の方向へゆっくり回ってください"
        else -> null
    }
    // Walking round: take each empty direction as the phone passes it, held still at a usable tilt.
    LaunchedEffect(heading, busy, still, tiltOk) {
        if (shot) return@LaunchedEffect
        val h = heading ?: return@LaunchedEffect
        val slot = current ?: return@LaunchedEffect
        if (!busy && still && tiltOk && state.photos[slot] == null && angleBetween(h, slot * SLOT_DEGREES) < CAPTURE_WINDOW) {
            capture { jpeg, t, _ -> state.take(slot, jpeg, t) }
        }
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        FocusBrackets(Modifier.align(Alignment.Center).fillMaxWidth(0.66f).aspectRatio(0.8f))
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (shot) {
                Text("物体全体が枠に入るように撮影してください", color = Color.White, fontSize = 15.sp)
                Text("写真の物体に立体を重ねて、展開図に開きます　・　傾き ${tilt.roundToInt()}°", color = Color.White, fontSize = 13.sp)
            } else {
                Text("物体を枠に入れたまま、ゆっくり周りを一周してください", color = Color.White, fontSize = 15.sp)
                Text("撮影済み ${state.count} / $SLOTS 方向　・　傾き ${tilt.roundToInt()}°", color = Color.White, fontSize = 15.sp)
            }
            (state.error.takeIf { shot } ?: message ?: hint)?.let { Text(it, color = Color(0xFFFFDA43), fontSize = 13.sp) }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (shot) {
                if (state.locating) {
                    CircularProgressIndicator(color = Color.White)
                    Text("写真の物体に立体を合わせています…", color = Color.White, fontSize = 13.sp)
                }
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { torch = !torch }) { Text(if (torch) "ライト ON" else "ライト OFF", color = Color.White) }
                    Button(onClick = { capture { jpeg, t, h -> state.locate(jpeg, t, h) } }, enabled = !busy && !state.locating) {
                        Text(if (busy) "撮影中" else "撮影して重ねる")
                    }
                }
                OutlinedButton(onClick = { state.showResult() }, modifier = Modifier.padding(top = 8.dp)) {
                    Text("撮影せずに結果を見る", color = Color.White)
                }
            } else {
                OrbitRing(state, heading, Modifier.size(120.dp))
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { torch = !torch }) { Text(if (torch) "ライト ON" else "ライト OFF", color = Color.White) }
                    Button(onClick = {
                        val slot = current ?: state.photos.indexOfFirst { it == null }.coerceAtLeast(0)
                        capture { jpeg, t, _ -> state.take(slot, jpeg, t) }
                    }, enabled = !busy) {
                        Text(if (busy) "撮影中" else "この向きで撮る")
                    }
                }
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { state.restart() }) { Text("最初から", color = Color.White) }
                    Button(onClick = onSend, enabled = state.count >= MIN_PHOTOS) { Text("Macで解析") }
                }
                if (state.count < MIN_PHOTOS) {
                    Text("あと ${MIN_PHOTOS - state.count} 方向以上撮ると解析できます", color = Color.White, fontSize = 12.sp)
                }
            }
        }
    }
}

/** Corner brackets: keep the object inside, with room around it. */
@Composable
fun FocusBrackets(modifier: Modifier) {
    Canvas(modifier) {
        val arm = size.minDimension * 0.12f
        val stroke = 3.dp.toPx()
        val c = Color.White.copy(alpha = 0.85f)
        for ((x, y) in listOf(0f to 0f, size.width to 0f, 0f to size.height, size.width to size.height)) {
            val sx = if (x == 0f) 1f else -1f
            val sy = if (y == 0f) 1f else -1f
            drawLine(c, Offset(x, y), Offset(x + sx * arm, y), stroke, StrokeCap.Round)
            drawLine(c, Offset(x, y), Offset(x, y + sy * arm), stroke, StrokeCap.Round)
        }
    }
}

/** Ring of 12 directions (green when taken) with a needle for the phone's heading. */
@Composable
private fun OrbitRing(state: ScanState, heading: Double?, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = 10.dp.toPx()
        val radius = size.minDimension / 2 - stroke
        for (i in 0 until SLOTS) {
            drawArc(
                color = if (state.photos[i] != null) Color(0xFF30B698) else Color.White.copy(alpha = 0.35f),
                startAngle = (i * SLOT_DEGREES - 90 - 13).toFloat(), sweepAngle = 26f, useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
                style = Stroke(stroke),
            )
        }
        heading?.let {
            val a = Math.toRadians(it - 90)
            drawLine(Color(0xFFFFDA43), center, Offset(center.x + (radius * cos(a)).toFloat(), center.y + (radius * sin(a)).toFloat()), 4.dp.toPx())
        }
    }
}
