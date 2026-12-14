package com.lumen.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Size
import androidx.camera.core.AspectRatioStrategy
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private suspend fun Context.awaitCameraProvider(): ProcessCameraProvider = suspendCoroutine { cont ->
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({ cont.resume(future.get()) }, ContextCompat.getMainExecutor(this))
}

fun formatZoom(r: Float): String =
    if (abs(r - Math.round(r)) < 0.05f) "${Math.round(r)}x"
    else String.format(Locale.US, "%.1f", r).removePrefix("0") + "x"

/** Smoothly ramps the camera zoom (ease in/out). */
private suspend fun animateZoom(cam: Camera, from: Float, to: Float, ms: Int) {
    val start = withFrameNanos { it }
    while (true) {
        val now = withFrameNanos { it }
        val t = ((now - start) / 1_000_000f / ms).coerceIn(0f, 1f)
        val e = t * t * (3f - 2f * t)
        cam.cameraControl.setZoomRatio(from + (to - from) * e)
        if (t >= 1f) break
    }
}

/** Crops [bmp] around the locked subject so it fills ~85% of a 3:4 frame. */
private fun subjectCrop(bmp: Bitmap, s: Subject?): Bitmap {
    if (s == null || s.lost) return bmp
    val side = (max(s.w, s.h) / 0.85f).coerceIn(0.35f, 1f)
    val half = side / 2f
    val cx = s.cx.coerceIn(half, 1f - half)
    val cy = s.cy.coerceIn(half, 1f - half)
    val x = ((cx - half) * bmp.width).roundToInt().coerceIn(0, bmp.width - 1)
    val y = ((cy - half) * bmp.height).roundToInt().coerceIn(0, bmp.height - 1)
    val w = (side * bmp.width).roundToInt().coerceIn(1, bmp.width - x)
    val h = (side * bmp.height).roundToInt().coerceIn(1, bmp.height - y)
    return Bitmap.createBitmap(bmp, x, y, w, h)
}

@Composable
fun CameraScreen(
    lastThumb: Bitmap?,
    onCaptured: (bitmap: Bitmap, zoom: Float, tilt: Float) -> Unit,
    onOpenGallery: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val controller = remember { LockController() }

    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var flashOn by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(true) }
    var showLevel by remember { mutableStateOf(true) }
    var timerSec by remember { mutableIntStateOf(0) }
    var countdown by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var lockSupported by remember { mutableStateOf(true) }
    var zoomState by remember { mutableStateOf<ZoomState?>(null) }
    var roll by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    // Subject lock state
    var scanning by remember { mutableStateOf(false) }       // waiting for the user to draw a box
    var locking by remember { mutableStateOf(false) }        // box drawn, waiting for first analysis frame
    var subject by remember { mutableStateOf<Subject?>(null) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragEnd by remember { mutableStateOf<Offset?>(null) }
    var drawnRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var preLockZoom by remember { mutableFloatStateOf(1f) }
    var zoomJob by remember { mutableStateOf<Job?>(null) }
    var lastFocusMs by remember { mutableStateOf(0L) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    fun clearLock() {
        controller.active = false
        controller.pendingRect = null
        subject = null
        locking = false
        scanning = false
        drawnRect = null
    }

    fun startAutoZoom(s: Subject) {
        val cam = camera ?: return
        val zs = zoomState ?: return
        val z0 = zs.zoomRatio
        preLockZoom = z0
        val fit = 0.85f / max(s.w, s.h).coerceAtLeast(0.02f)
        val extent = max(abs(s.cx - 0.5f) + s.w / 2f, abs(s.cy - 0.5f) + s.h / 2f).coerceAtLeast(0.02f)
        val edgeLimit = 0.47f / extent
        val k = min(fit, edgeLimit).coerceAtLeast(1f)
        val target = (z0 * k).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
        zoomJob?.cancel()
        zoomJob = scope.launch { animateZoom(cam, z0, target, 800) }
    }

    // Bind camera
    LaunchedEffect(lensFacing) {
        clearLock()
        controller.mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val provider = context.awaitCameraProvider()
        val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val previewRs = ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()
        val captureRs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(ratio)
            .setResolutionStrategy(
                ResolutionStrategy(Size(4032, 3024), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            ).build()
        val analysisRs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(ratio)
            .setResolutionStrategy(
                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            ).build()

        val preview = Preview.Builder().setResolutionSelector(previewRs).build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val capture = ImageCapture.Builder()
            .setResolutionSelector(captureRs)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisRs)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor) { img ->
            try {
                if (controller.active) controller.process(img.toLuma(controller.mirror))
            } finally {
                img.close()
            }
        }

        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        provider.unbindAll()
        camera = try {
            lockSupported = true
            provider.bindToLifecycle(lifecycleOwner, selector, preview, capture, analysis)
        } catch (e: IllegalArgumentException) {
            // Device can't run preview + capture + analysis together: no subject lock.
            lockSupported = false
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
        }
        imageCapture = capture
    }

    LaunchedEffect(flashOn, imageCapture) {
        imageCapture?.flashMode = if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    }

    DisposableEffect(camera) {
        val live = camera?.cameraInfo?.zoomState
        val observer = Observer<ZoomState> {
            zoomState = it
            controller.zoom = it.zoomRatio
        }
        live?.observe(lifecycleOwner, observer)
        onDispose { live?.removeObserver(observer) }
    }

    // Receive tracker results on the main thread.
    DisposableEffect(controller) {
        controller.onSubject = { s ->
            mainExecutor.execute {
                if (controller.active) {
                    subject = s
                    if (locking) {
                        locking = false
                        startAutoZoom(s)
                    }
                }
            }
        }
        onDispose {
            controller.onSubject = null
            controller.active = false
            analysisExecutor.shutdown()
        }
    }

    // Keep focus + exposure on the subject while it moves.
    LaunchedEffect(subject) {
        val s = subject ?: return@LaunchedEffect
        val cam = camera ?: return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (!s.lost && now - lastFocusMs > 1200L && boxSize.width > 0) {
            lastFocusMs = now
            val p = previewView.meteringPointFactory.createPoint(s.cx * boxSize.width, s.cy * boxSize.height)
            cam.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(p, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .disableAutoCancel().build()
            )
        }
    }

    // Level sensor
    DisposableEffect(showLevel) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                roll = Math.toDegrees(atan2(e.values[0].toDouble(), e.values[1].toDouble())).toFloat()
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(listener) }
    }

    LaunchedEffect(focusPoint) {
        if (focusPoint != null) { delay(900); focusPoint = null }
    }

    fun capture() {
        val ic = imageCapture ?: return
        if (busy) return
        busy = true
        val zoom = zoomState?.zoomRatio ?: 1f
        val snap = subject
        val front = lensFacing == CameraSelector.LENS_FACING_FRONT
        val tilt = if (abs(roll) <= 15f) (if (front) -roll else roll) else 0f
        ic.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rotation = image.imageInfo.rotationDegrees.toFloat()
                val raw = image.toBitmap()
                image.close()
                scope.launch {
                    val bmp = withContext(Dispatchers.Default) {
                        val upright = Bitmap.createBitmap(
                            raw, 0, 0, raw.width, raw.height,
                            Matrix().apply { postRotate(rotation) }, true,
                        )
                        subjectCrop(upright, snap)
                    }
                    busy = false
                    onCaptured(bmp, zoom, tilt)
                }
            }

            override fun onError(exception: ImageCaptureException) {
                busy = false
            }
        })
    }

    fun onShutter() {
        if (busy || countdown > 0) return
        if (timerSec == 0) capture()
        else scope.launch {
            for (i in timerSec downTo 1) { countdown = i; delay(1000) }
            countdown = 0
            capture()
        }
    }

    Column(
        Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Top bar
        Row(
            Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.End),
        ) {
            Text("3:4", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
            ToggleGlyph("⚡", flashOn && hasFlash, enabled = hasFlash) { flashOn = !flashOn }
            ToggleGlyph("#", showGrid) { showGrid = !showGrid }
            ToggleGlyph("◐", showLevel) { showLevel = !showLevel }
        }

        // Viewfinder
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .clip(RoundedCornerShape(4.dp))
                .onSizeChanged { boxSize = it },
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

            // Gesture layers
            if (scanning) {
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { o -> dragStart = o; dragEnd = o },
                            onDrag = { change, _ -> dragEnd = change.position },
                            onDragEnd = {
                                val s = dragStart
                                val e = dragEnd
                                dragStart = null
                                dragEnd = null
                                val w = size.width.toFloat()
                                val h = size.height.toFloat()
                                if (s != null && e != null && w > 0f && h > 0f) {
                                    val l = min(s.x, e.x).coerceIn(0f, w)
                                    val t = min(s.y, e.y).coerceIn(0f, h)
                                    val r = max(s.x, e.x).coerceIn(0f, w)
                                    val b = max(s.y, e.y).coerceIn(0f, h)
                                    if (r - l > 60f && b - t > 60f) {
                                        drawnRect = androidx.compose.ui.geometry.Rect(l, t, r, b)
                                        scanning = false
                                        locking = true
                                        controller.pendingRect = floatArrayOf(l / w, t / h, r / w, b / h)
                                        controller.active = true
                                    }
                                }
                            },
                            onDragCancel = { dragStart = null; dragEnd = null },
                        )
                    }
                )
            } else {
                Box(
                    Modifier.fillMaxSize()
                        .pointerInput(camera) {
                            detectTapGestures { o ->
                                val cam = camera ?: return@detectTapGestures
                                val point = previewView.meteringPointFactory.createPoint(o.x, o.y)
                                cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                                focusPoint = o
                            }
                        }
                        .pointerInput(camera) {
                            detectTransformGestures { _, _, zoomChange, _ ->
                                val cam = camera ?: return@detectTransformGestures
                                zoomJob?.cancel()
                                val current = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                                cam.cameraControl.setZoomRatio(current * zoomChange)
                            }
                        }
                )
            }

            // Overlays
            Canvas(Modifier.fillMaxSize()) {
                if (showGrid) {
                    val c = Color.White.copy(alpha = 0.3f)
                    for (i in 1..2) {
                        drawLine(c, Offset(size.width * i / 3f, 0f), Offset(size.width * i / 3f, size.height), 1.dp.toPx())
                        drawLine(c, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), 1.dp.toPx())
                    }
                }
                focusPoint?.let {
                    drawCircle(Yellow, 30.dp.toPx(), it, style = Stroke(1.5.dp.toPx()))
                }
                val s = dragStart
                val e = dragEnd
                val sub = subject
                val boxColor: Color
                var tl: Offset? = null
                var sz: GSize? = null
                if (s != null && e != null) {
                    boxColor = Yellow
                    tl = Offset(min(s.x, e.x), min(s.y, e.y))
                    sz = GSize(abs(e.x - s.x), abs(e.y - s.y))
                } else if (sub != null) {
                    boxColor = if (sub.lost) Color(0xFFFF453A) else Yellow
                    val bw = sub.w * size.width
                    val bh = sub.h * size.height
                    tl = Offset(sub.cx * size.width - bw / 2f, sub.cy * size.height - bh / 2f)
                    sz = GSize(bw, bh)
                } else {
                    boxColor = Yellow
                    drawnRect?.let { tl = it.topLeft; sz = GSize(it.width, it.height) }
                }
                val t = tl
                val z = sz
                if (t != null && z != null) {
                    drawRoundRect(boxColor, t, z, CornerRadius(6.dp.toPx()), style = Stroke(2.5.dp.toPx()))
                    drawCircle(boxColor, 4.dp.toPx(), Offset(t.x + z.width, t.y + z.height))
                }
            }

            if (showLevel) {
                val level = abs(roll) < 1f
                Box(
                    Modifier.align(Alignment.Center).fillMaxWidth(0.34f).height(2.dp)
                        .rotate(-roll)
                        .background(if (level) Yellow else Color.White.copy(alpha = 0.7f))
                )
            }

            // Zoom chips
            val zs = zoomState
            val minZ = zs?.minZoomRatio ?: 1f
            val maxZ = zs?.maxZoomRatio ?: 1f
            val stops = buildList {
                if (minZ < 0.95f) add(minZ)
                for (z in listOf(1f, 2f, 5f, 10f)) if (z <= maxZ + 0.01f) add(z)
            }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                    .clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val cur = zs?.zoomRatio ?: 1f
                val nearest = stops.minByOrNull { abs(it - cur) }
                stops.forEach { z ->
                    val selected = z == nearest && abs(cur - z) < 0.5f * z
                    val label = if (selected && abs(cur - z) >= 0.05f)
                        String.format(Locale.US, "%.1f×", cur) else formatZoom(z)
                    Text(
                        label,
                        color = if (selected) Yellow else Color.White,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clip(CircleShape).clickable {
                            zoomJob?.cancel()
                            val cam = camera
                            if (cam != null) zoomJob = scope.launch { animateZoom(cam, cur, z, 350) }
                        }.padding(horizontal = 9.dp, vertical = 6.dp),
                    )
                }
            }

            if (countdown > 0) {
                Text(
                    "$countdown", color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Light,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }

        // Hint
        val sub = subject
        Text(
            when {
                scanning -> "Size the frame. It locks when you let go."
                locking -> "Locking on…"
                sub != null && sub.lost -> "Lost the subject. Point back at it."
                sub != null -> "Locked on subject · shutter crops to it"
                else -> "Tap to focus · pinch to zoom"
            },
            color = when {
                sub != null && sub.lost -> Color(0xFFFF453A)
                scanning || locking || sub != null -> Yellow
                else -> Color.White.copy(alpha = 0.5f)
            },
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 10.dp),
        )

        // Timer + flip row
        Row(
            Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (timerSec == 0) "⏱" else "⏱ ${timerSec}s",
                color = if (timerSec == 0) Color.White else Yellow, fontSize = 18.sp,
                modifier = Modifier.clickable {
                    timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }
                }.padding(8.dp),
            )
            Text(
                "⟲", color = Color.White, fontSize = 22.sp,
                modifier = Modifier.clickable {
                    lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                        CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                }.padding(8.dp),
            )
        }

        // Shutter row
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 28.dp)) {
            Box(
                Modifier.align(Alignment.CenterStart).size(46.dp).clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF1C1C1E)).clickable { onOpenGallery() },
            ) {
                if (lastThumb != null) {
                    Image(lastThumb.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Box(
                Modifier.align(Alignment.Center).size(78.dp)
                    .border(4.dp, Color.White, CircleShape).padding(6.dp)
                    .clip(CircleShape).background(if (busy) Color.Gray else Color.White)
                    .clickable { onShutter() },
            )
            if (lockSupported) {
                val hasLock = subject != null || locking
                Box(
                    Modifier.align(Alignment.CenterEnd).size(46.dp).clip(CircleShape)
                        .background(Color(0xFF1C1C1E))
                        .clickable {
                            when {
                                hasLock -> {
                                    // Reset: drop the lock and zoom back out.
                                    val cam = camera
                                    val back = preLockZoom
                                    val from = zoomState?.zoomRatio ?: back
                                    clearLock()
                                    zoomJob?.cancel()
                                    if (cam != null) zoomJob = scope.launch { animateZoom(cam, from, back, 600) }
                                }
                                scanning -> scanning = false
                                else -> scanning = true
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when { hasLock -> "↺"; scanning -> "✕"; else -> "✦" },
                        color = if (scanning) Color.White else Yellow, fontSize = 20.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleGlyph(glyph: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        glyph,
        color = when {
            !enabled -> Color.White.copy(alpha = 0.25f)
            on -> Yellow
            else -> Color.White.copy(alpha = 0.8f)
        },
        fontSize = 18.sp,
        modifier = Modifier.clickable(enabled = enabled) { onClick() }.padding(4.dp),
    )
}
