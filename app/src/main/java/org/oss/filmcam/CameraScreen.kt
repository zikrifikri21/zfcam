package org.oss.filmcam

import android.graphics.Bitmap
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import android.util.Range
import android.hardware.camera2.CameraCharacteristics
import kotlin.math.log2
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.Camera2Interop
import androidx.annotation.OptIn
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCaptureSession
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.activity.compose.BackHandler
import android.os.LocaleList
import android.os.Build
import android.app.LocaleManager
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.provider.MediaStore
import android.graphics.BitmapFactory
import android.content.Context
import android.content.ContentUris
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.clipPath
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.border
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size as DrawSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToInt

private const val PREVIEW_LONG_EDGE = 320 // ponytail: smaller = faster preview and video; photos are unaffected
private const val SKIN_W = 1152f
private const val SKIN_H = 2048f
// The screen with its bezel: as wide as the skin's own frame, between the mode buttons and the zoom slider.
private const val SCREEN_Y = 325
private const val SCREEN_H = 960
private const val BEZEL = 18
private val FLASH_NAMES = arrayOf(R.string.flash_auto, R.string.flash_on, R.string.flash_off)

/**
 * The ZCAM design (zcam_camera_frame.html): one 1152x2048 skin image with the live
 * viewfinder and working controls laid over it, all in skin-pixel coordinates.
 * The screen area is stretched so the camera fills taller phones. The ratio pill (or
 * gear) picks 16:9 or 4:3; tilting the phone picks portrait or landscape; tapping
 * the screen focuses there.
 */
@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun CameraScreen(activity: MainActivity) {
    val prefs = remember { activity.getPreferences(Context.MODE_PRIVATE) }
    var settings by rememberSaveable { mutableStateOf(false) } // survives a language change
    // Stops of exposure compensation; the reference app uses none.
    var ev by remember { mutableFloatStateOf(prefs.getFloat("ev3", 0f)) }
    var fourThree by remember { mutableStateOf(prefs.getBoolean("fourThree", false)) }
    var tilt by remember { mutableIntStateOf(0) }
    var front by remember { mutableStateOf(false) }
    var video by rememberSaveable { mutableStateOf(false) }
    var hud by remember { mutableStateOf(prefs.getBoolean("hud", false)) } // text and marks over the picture
    var effectMode by remember { mutableIntStateOf(FilmEffect.mode) }
    var shot by remember { mutableStateOf<Bitmap?>(null) }
    var shots by remember { mutableIntStateOf(0) }
    var thumb by remember { mutableStateOf<Bitmap?>(null) }
    var older by remember { mutableStateOf<Bitmap?>(null) } // second newest, on the small print
    var analysisUse by remember { mutableStateOf<ImageAnalysis?>(null) }
    val flight = remember { Animatable(1f) }
    val blink = remember { Animatable(0f) }
    val pulse = remember { Animatable(1f) }
    var flash by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var maxZoom by remember { mutableFloatStateOf(4f) }
    var flips by remember { mutableIntStateOf(0) }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var message by remember { mutableStateOf("" to 0) }
    fun notify(text: String) {
        message = text to message.second + 1
    }

    val analyzer = remember { Executors.newSingleThreadExecutor() }
    // Preview grain runs beside the next frame instead of holding it back.
    val finisher = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            analyzer.execute { finisher.shutdown() } // after the frame in flight has handed over
            analyzer.shutdown()
        }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { activity.applyEffectAndSave(it) }
    }

    // Clockwise device rotation, snapped to a quadrant with some hysteresis.
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(activity) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val nearest = (degrees + 45) / 90 * 90 % 360
                val off = minOf(Math.floorMod(degrees - nearest, 360), Math.floorMod(nearest - degrees, 360))
                if (off <= 30) tilt = nearest
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }
    LaunchedEffect(tilt, camera) { activity.imageCapture?.targetRotation = surfaceRotation(tilt) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Denied just means a silent video.
        activity.startRecording(fourThree, frameRotation(tilt, front))
    }
    fun toggleRecording() {
        if (activity.recording) {
            activity.stopRecording()
        } else if (ContextCompat.checkSelfPermission(activity, android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        } else {
            activity.startRecording(fourThree, frameRotation(tilt, front))
        }
    }
    LaunchedEffect(ev, camera) {
        val bound = camera ?: return@LaunchedEffect
        val state = bound.cameraInfo.exposureState
        if (state.isExposureCompensationSupported) {
            val index = (ev / state.exposureCompensationStep.toFloat()).roundToInt()
            bound.cameraControl.setExposureCompensationIndex(
                index.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper),
            )
        }
    }
    fun nextEv() {
        ev = EV_STOPS[(EV_STOPS.indexOfFirst { it == ev } + 1) % EV_STOPS.size]
        prefs.edit().putFloat("ev3", ev).apply()
    }
    // For video the reference app runs the camera at 13 fps: every frame may expose longer, so a dim
    // room comes out brighter. Switching with the mode, not the shutter, keeps a clip from starting dark.
    LaunchedEffect(video, camera) {
        val control = Camera2CameraControl.from(camera?.cameraControl ?: return@LaunchedEffect)
        if (video) {
            control.setCaptureRequestOptions(
                CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(13, 13)).build(),
            )
        } else {
            control.clearCaptureRequestOptions()
        }
    }
    LaunchedEffect(activity.recording) {
        camera?.cameraControl?.enableTorch(activity.recording && flash == 1)
    }

    LaunchedEffect(fourThree, front) {
        val future = ProcessCameraProvider.getInstance(activity)
        val provider = suspendCoroutine { cont ->
            future.addListener({ cont.resume(future.get()) }, ContextCompat.getMainExecutor(activity))
        }
        val aspect = if (fourThree) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(
                        ResolutionStrategy(if (fourThree) Size(640, 480) else Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    )
                    .build(),
            )
            .setTargetRotation(Surface.ROTATION_0)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .also { builder ->
                // Scene light for the AUTO look: what exposure the camera needed, minus the user's compensation.
                val camera2 = Camera2Interop.Extender(builder)
                // The reference app holds the camera at 20 fps, which sets how long it may expose.
                val steady = Range(20, 20)
                val lens = if (front) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                val supported = provider.availableCameraInfos.firstOrNull { it.lensFacing == lens }
                    ?.let { Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) }
                if (supported?.contains(steady) == true) {
                    camera2.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, steady)
                }
                camera2.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        FilmEffect.sceneEv = sceneEv(
                            result.get(CaptureResult.LENS_APERTURE),
                            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1e9f },
                            result.get(CaptureResult.SENSOR_SENSITIVITY),
                        ) + ev
                    }
                })
            }
            .build()
        var finishing: Future<*>? = null
        analysis.setAnalyzer(analyzer) { image ->
            val (full, degrees) = image.use { it.toBitmap() to it.imageInfo.rotationDegrees.toFloat() }
            // Frames are upright for a portrait phone; turn the photo when the phone is held sideways.
            val turn = surfaceRotation(tilt) * 90f
            activity.offerFrame { activity.rotate(full, degrees + if (front) turn else (360f - turn) % 360f) }
            // The preview only needs a small picture: shrunk in halves (one big step aliases), then turned.
            val upright = activity.rotate(FilmEffect.downscale(full, PREVIEW_LONG_EDGE), degrees)
            FilmEffect.holdLook = activity.recording // like the reference app, a clip keeps the look it started with
            val recording = activity.recording
            val developed = FilmEffect.apply(upright, PREVIEW_LONG_EDGE)
            if (recording) activity.video.frame(developed)
            finishing?.get() // never more than one frame waiting
            finishing = finisher.submit { frame = FilmEffect.speckled(developed) }
        }
        val capture = ImageCapture.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .setTargetRotation(surfaceRotation(tilt))
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()
        activity.imageCapture = capture
        analysisUse = analysis

        provider.unbindAll()
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        camera = provider.bindToLifecycle(activity, selector, analysis, capture).also {
            maxZoom = minOf(4f, it.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f).coerceAtLeast(1f)
            zoom = zoom.coerceIn(1f, maxZoom)
            it.cameraControl.setZoomRatio(zoom)
        }
    }

    fun setZoom(value: Float) {
        zoom = value.coerceIn(1f, maxZoom)
        camera?.cameraControl?.setZoomRatio(zoom)
        notify("ZOOM " + String.format(Locale.US, "%.1fX", zoom))
    }

    /** Tap position in upright picture coordinates (0..1) to the camera's sensor frame. */
    fun focusAt(x: Float, y: Float) {
        val use = analysisUse ?: return
        val sx = if (front) 1f - y else y
        val sy = if (front) x else 1f - x
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f, use).createPoint(sx, sy)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF).build()) // AF only: exposure stays auto
        notify(activity.getString(R.string.focus))
    }

    // Capture animation from the design: blink, then the print flies into the gallery.
    LaunchedEffect(shots) {
        if (shots == 0) return@LaunchedEffect
        blink.snapTo(0.9f)
        blink.animateTo(0f, tween(250))
    }
    LaunchedEffect(shots) {
        if (shots == 0) return@LaunchedEffect
        val picture = shot
        try {
            flight.snapTo(0f)
            flight.animateTo(1f, tween(750, easing = CubicBezierEasing(0.5f, 0f, 0.3f, 1f)))
        } finally { // a second shot cancels the flight; the picture still moves down the line
            older = thumb
            thumb = picture
        }
        pulse.animateTo(1.12f, tween(125))
        pulse.animateTo(1f, tween(125))
        shot = null
    }
    LaunchedEffect(Unit) {
        val two = withContext(Dispatchers.IO) { newestPhotos(activity, 2) }
        if (thumb == null) {
            thumb = two.getOrNull(0)
            older = two.getOrNull(1)
        }
    }
    LaunchedEffect(activity.notice) {
        if (activity.notice.second > 0) notify(activity.notice.first)
    }
    LaunchedEffect(activity.saved) {
        if (activity.saved > 0) notify(activity.getString(R.string.saved_photo))
    }

    val skin = ImageBitmap.imageResource(R.drawable.zcam_skin)
    val videoShutter = ImageBitmap.imageResource(R.drawable.zcam_video)
    val cutout = WindowInsets.displayCutout.getTop(LocalDensity.current)
    val landscape = tilt % 180 != 0
    val ratio = if (fourThree) (if (landscape) "4:3" else "3:4") else (if (landscape) "16:9" else "9:16")
    fun nextEffect() {
        effectMode = (effectMode + 1) % EFFECT_LABELS.size
        FilmEffect.mode = effectMode
        prefs.edit().putInt("effect", effectMode).apply()
        notify(activity.getString(EFFECT_NOTICES[effectMode]))
    }
    fun toggleRatio() {
        if (activity.recording) return
        fourThree = !fourThree
        prefs.edit().putBoolean("fourThree", fourThree).apply()
        notify(activity.getString(R.string.ratio, if (fourThree) "4:3" else "16:9"))
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF171C20)), contentAlignment = Alignment.Center) {
        var u = maxWidth / SKIN_W
        val cut = with(LocalDensity.current) { cutout.toDp() / u }.roundToInt()
        var extra = (maxHeight / u).toInt() - SKIN_H.toInt() - cut
        var top = cut
        if (extra < 0) { // shorter than 9:16: letterbox instead
            u = minOf(u, maxHeight / SKIN_H)
            extra = 0
            top = 0
        }
        // Skin-pixel y of a control below the stretched screen.
        fun low(y: Int) = y + top + extra

        Box(Modifier.requiredSize(u * SKIN_W, u * (SKIN_H.toInt() + top + extra))) {
            // Three slices; only two plain brushed-metal rows are stretched.
            Canvas(Modifier.fillMaxSize()) {
                val k = size.width / SKIN_W
                fun slice(srcY: Int, srcH: Int, dstY: Int, dstH: Int) {
                    val b = skin.width / SKIN_W
                    drawImage(
                        skin,
                        srcOffset = IntOffset(0, (srcY * b).roundToInt()),
                        srcSize = IntSize(skin.width, (srcH * b).roundToInt()),
                        dstOffset = IntOffset(0, (dstY * k).roundToInt()),
                        dstSize = IntSize(size.width.roundToInt(), (dstH * k).roundToInt() + 1),
                    )
                }
                slice(0, 10, 0, 10)
                if (top > 0) slice(10, 2, 10, top)
                slice(10, 790, 10 + top, 790)
                if (extra > 0) slice(800, 2, 800 + top, extra)
                slice(800, SKIN_H.toInt() - 800, 800 + top + extra, SKIN_H.toInt() - 800)
            }

            val rim = RoundedCornerShape(u * 40)
            Box(Modifier.at(u, 32, SCREEN_Y + top, 1088, SCREEN_H + extra).clip(rim).background(SILVER).border(u * 4, EDGE, rim))
            Viewfinder(
                u, Modifier.at(u, 32 + BEZEL, SCREEN_Y + top + BEZEL, 1088 - 2 * BEZEL, SCREEN_H + extra - 2 * BEZEL), frame, front, video, activity.recording,
                zoom, ratio, evLabel(ev), tilt, hud, ::focusAt,
            )
            Box(Modifier.at(u, 32 + BEZEL, SCREEN_Y + top + BEZEL, 1088 - 2 * BEZEL, SCREEN_H + extra - 2 * BEZEL).graphicsLayer { alpha = blink.value }.background(Color.White))

            Press(skin, u, 411, 228, 153, 65, 99, stringResource(R.string.a11y_photo), 228 + top) {
                if (!activity.recording) { video = false; notify(activity.getString(R.string.photo_mode)) }
            }
            Press(skin, u, 588, 228, 153, 65, 99, stringResource(R.string.a11y_video), 228 + top) { video = true; notify(activity.getString(R.string.video_mode)) }
            if (video) {
                Box(Modifier.at(u, 588, 228 + top, 153, 65).border(u * 5, Color(0xFF39D6E8), RoundedCornerShape(50)))
            }
            RatioPill(u, 112, 228 + top, 210, tilt, stringResource(EFFECT_LABELS[effectMode]), stringResource(R.string.a11y_day_night)) {
                nextEffect()
            }
            RatioPill(u, 870, 228 + top, 170, tilt, ratio, stringResource(R.string.a11y_ratio), ::toggleRatio)
            Hit(u, 1020, 50 + top, 100, 100, stringResource(R.string.a11y_settings)) { settings = true }

            Press(skin, u, 436, 1448, 280, 280, 140, stringResource(R.string.a11y_shutter), low(1448), videoShutter.takeIf { video }) {
                if (video) {
                    toggleRecording()
                } else {
                    shot = frame?.let { if (front) mirror(it) else it }
                    shots++
                    activity.capturePhoto(withFlash = flash == 1 || (flash == 0 && FilmEffect.sceneEv < 1f))
                }
            }
            if (activity.recording) {
                Box(Modifier.at(u, 462, low(1474), 228, 228).border(u * 12, Color(0xFFFF3B30), CircleShape))
            }
            Press(skin, u, 860, 1508, 166, 166, 83, stringResource(R.string.a11y_flip), low(1508)) {
                if (!activity.recording) {
                    front = !front
                    flips++
                    notify(activity.getString(if (front) R.string.front_camera else R.string.back_camera))
                }
            }
            // The arrows turn half a circle on every flip.
            Canvas(Modifier.at(u, 886, low(1534), 114, 114).rotate(flips * 180f)) {
                val circle = Path().apply { addOval(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height)) }
                clipPath(circle) { skinPart(skin, 886, 1534, 114, 114) }
            }
            Press(skin, u, 127, 1510, 170, 162, 22, stringResource(R.string.a11y_gallery), low(1510)) { gallery.launch("image/*") }

            thumb?.let { picture ->
                Box(Modifier.at(u, 127, low(1510), 170, 162).graphicsLayer { scaleX = pulse.value; scaleY = pulse.value }) {
                    Canvas(Modifier.fillMaxSize()) { skinPart(skin, 127, 1510, 170, 162) }
                    Image(
                        picture.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.at(u, 11, 10, 143, 140).clip(RoundedCornerShape(u * 12)).rotate((360f - tilt) % 360f),
                    )
                    // The design's small print lies on top of the picture: paint it back.
                    Canvas(Modifier.fillMaxSize()) {
                        val k = size.width / 170f
                        val print = Path().apply {
                            moveTo(127.4f * k, 101f * k)
                            lineTo(183.4f * k, 111.6f * k)
                            lineTo(171.6f * k, 174.4f * k)
                            lineTo(114f * k, 163f * k)
                            close()
                        }
                        clipPath(print) { skinPart(skin, 127, 1510, 170, 162) }
                    }
                    older?.let { previous ->
                        Image(
                            previous.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop,
                            modifier = Modifier.at(u, 125, 110, 49, 44).graphicsLayer { rotationZ = 10.6f }.rotate((360f - tilt) % 360f),
                        )
                    }
                }
            }

            ZoomSlider(skin, u, Modifier.at(u, 127, low(1327), 355, 60), zoom, maxZoom, ::setZoom)
            Hit(u, 60, low(1327), 60, 60, stringResource(R.string.a11y_zoom_out)) { setZoom(zoom - 0.5f) }
            Hit(u, 490, low(1327), 60, 60, stringResource(R.string.a11y_zoom_in)) { setZoom(zoom + 0.5f) }

            FlashSwitch(skin, u, flash, low(0)) {
                flash = (flash + 1) % 3
                camera?.cameraControl?.enableTorch(activity.recording && flash == 1)
                notify(activity.getString(FLASH_NAMES[flash]))
            }

            // The print: from the screen to the gallery button, through a small dip.
            shot?.let { picture ->
                if (flight.value < 1f) {
                    Image(
                        picture.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.at(u, 32 + BEZEL, SCREEN_Y + top + BEZEL, 1088 - 2 * BEZEL, SCREEN_H + extra - 2 * BEZEL)
                            .graphicsLayer {
                                val p = flight.value
                                val k = size.width / (1088 - 2 * BEZEL)
                                val endX = (138 - 32 - BEZEL) * k
                                val endY = (low(1520) - (SCREEN_Y + top + BEZEL)) * k
                                val endSx = 143f / (1088 - 2 * BEZEL)
                                val endSy = 140f / (SCREEN_H + extra - 2 * BEZEL)
                                fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
                                val first = p < 0.3f
                                val t = if (first) p / 0.3f else (p - 0.3f) / 0.7f
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                                translationX = if (first) mix(0f, 52 * k, t) else mix(52 * k, endX, t)
                                translationY = if (first) mix(0f, 40 * k, t) else mix(40 * k, endY, t)
                                scaleX = if (first) mix(1f, 0.9f, t) else mix(0.9f, endSx, t)
                                scaleY = if (first) mix(1f, 0.9f, t) else mix(0.9f, endSy, t)
                                shadowElevation = 8.dp.toPx()
                            }
                            .border(u * 14, Color.White),
                    )
                }
            }

            if (settings) {
                BackHandler { settings = false }
                SettingsPanel(
                    u, activity, ratio, stringResource(EFFECT_LABELS[effectMode]),
                    ::toggleRatio, ::nextEffect, evLabel(ev), ::nextEv,
                    hud, { hud = !hud; prefs.edit().putBoolean("hud", hud).apply() },
                ) { settings = false }
            }

            Status(u, low(1950), if (activity.developing > 0) stringResource(R.string.developing) else null, message)
        }
    }
}

private fun surfaceRotation(tilt: Int) = when (tilt) {
    90 -> Surface.ROTATION_270
    180 -> Surface.ROTATION_180
    270 -> Surface.ROTATION_90
    else -> Surface.ROTATION_0
}

/** Clockwise turn that makes a screen-aligned frame upright; mirrored for selfies. */
private fun frameRotation(tilt: Int, front: Boolean) = if (front) (360 - tilt) % 360 else tilt

/** Small decodes of this app's newest photos; reading our own files needs no permission. */
private fun newestPhotos(context: Context, count: Int): List<Bitmap> = runCatching {
    val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    context.contentResolver.query(
        images, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
        arrayOf("ZFCAM%", "FILMCAM%"), // FILMCAM: photos saved before the rename
        "${MediaStore.MediaColumns.DATE_ADDED} DESC",
    )?.use { rows ->
        buildList {
            while (size < count && rows.moveToNext()) {
                context.contentResolver.openInputStream(ContentUris.withAppendedId(images, rows.getLong(0)))?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })?.let(::add)
                }
            }
        }
    }.orEmpty()
}.getOrDefault(emptyList())

private fun mirror(b: Bitmap): Bitmap =
    Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { preScale(-1f, 1f) }, false)

private val EV_STOPS = listOf(-2f, -1.7f, -1.3f, -1f, -0.7f, 0f, 0.7f)

private fun evLabel(ev: Float) = if (ev == 0f) "0" else String.format(Locale.US, "%+.1f", ev)

/** Exposure value at ISO 100; NaN if anything is missing. */
internal fun sceneEv(aperture: Float?, seconds: Float?, iso: Int?): Float =
    if (aperture == null || seconds == null || iso == null || seconds <= 0f || iso <= 0) Float.NaN
    else log2(aperture * aperture / seconds) - log2(iso / 100f)

private val EFFECT_LABELS = listOf(R.string.auto, R.string.day, R.string.night) // FilmEffect.AUTO, DAY, NIGHT
private val EFFECT_NOTICES = listOf(R.string.auto_effect, R.string.day_effect, R.string.night_effect)

private val LANGUAGES = listOf("" to "", "en" to "English", "id" to "Bahasa Indonesia", "ja" to "日本語")

// Same materials as the artwork: brushed silver body, LCD bar, chrome pill buttons.
private val SILVER = Brush.verticalGradient(listOf(Color(0xFFE4E7E9), Color(0xFFB4BBC0)))
private val CHROME = Brush.verticalGradient(listOf(Color(0xFFF2F4F6), Color(0xFFB9C0C5)))
private val EDGE = Color(0xFF6F787E)
private val INK = Color(0xFF14191B)

/** The dark display strip of the header, with its cyan inner line. */
private fun Modifier.lcd(u: Dp): Modifier {
    val shape = RoundedCornerShape(u * 22)
    return clip(shape)
        .background(Color(0xFF1F2D36))
        .border(u * 6, Color(0xFF10262E), shape)
        .padding(u * 6)
        .border(u * 2, Color(0xFF3FA9B8), RoundedCornerShape(u * 17))
}

@Composable
private fun SettingsPanel(
    u: Dp, context: Context, ratio: String, effect: String,
    onRatio: () -> Unit, onEffect: () -> Unit, exposure: String, onExposure: () -> Unit,
    hud: Boolean, onHud: () -> Unit, onClose: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color(0x80000000))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        val body = RoundedCornerShape(u * 46)
        Column(
            Modifier.width(u * 960)
                .clip(body)
                .background(SILVER)
                .border(u * 5, EDGE, body)
                .padding(u * 5)
                .border(u * 4, Color(0xCCFFFFFF), RoundedCornerShape(u * 41))
                .pointerInput(Unit) { detectTapGestures { } } // taps inside must not close it
                .padding(u * 30),
            verticalArrangement = Arrangement.spacedBy(u * 22),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().lcd(u).padding(horizontal = u * 30, vertical = u * 20)) {
                BasicText(stringResource(R.string.settings), style = hudStyle(u, 46, Color(0xFFAFF8FC)))
            }
            SettingRow(u, stringResource(R.string.set_ratio), ratio, onRatio)
            SettingRow(u, stringResource(R.string.set_effect), effect, onEffect)
            SettingRow(u, stringResource(R.string.set_exposure), exposure, onExposure)
            SettingRow(u, stringResource(R.string.set_hud), if (hud) "ON" else "OFF", onHud)
            // Per-app language is a system feature from Android 13; older phones follow the system.
            if (Build.VERSION.SDK_INT >= 33) {
                val locales = context.getSystemService(LocaleManager::class.java)
                val tag = locales.applicationLocales.toLanguageTags().substringBefore('-')
                val index = LANGUAGES.indexOfFirst { it.first == tag || (tag == "in" && it.first == "id") }.coerceAtLeast(0)
                val name = if (index == 0) stringResource(R.string.language_system) else LANGUAGES[index].second
                SettingRow(u, stringResource(R.string.set_language), name) {
                    locales.applicationLocales = LocaleList.forLanguageTags(LANGUAGES[(index + 1) % LANGUAGES.size].first)
                }
            }
            Box(Modifier.width(u * 360).chrome(u, onClose).padding(vertical = u * 22), contentAlignment = Alignment.Center) {
                BasicText(stringResource(R.string.close), style = hudStyle(u, 34, INK).copy(shadow = null))
            }
            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            BasicText("ZFCAM $version  •  DIGITAL CCD CAMERA", style = hudStyle(u, 24, Color(0xFF4A5459)).copy(shadow = null))
        }
    }
}

private fun Modifier.chrome(u: Dp, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(50)
    return clip(shape).background(CHROME).border(u * 4, EDGE, shape).clickable(role = Role.Button, onClick = onClick)
}

/** A recessed silver strip holding the name and a chrome pill with the current value. */
@Composable
private fun SettingRow(u: Dp, name: String, value: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(u * 28)
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(Color(0x14000000))
            .border(u * 3, Color(0x66FFFFFF), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = u * 34, end = u * 18, top = u * 18, bottom = u * 18),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(name, style = hudStyle(u, 36, INK).copy(shadow = null))
        Box(Modifier.width(u * 330).chrome(u, onClick).padding(vertical = u * 18), contentAlignment = Alignment.Center) {
            BasicText(value, style = hudStyle(u, 34, INK).copy(shadow = null))
        }
    }
}

@Composable
private fun RatioPill(u: Dp, x: Int, y: Int, w: Int, tilt: Int, label: String, action: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    // Sideways a turned capsule would stick out of the panel: become a disc and turn only the content.
    val sideways = tilt % 180 != 0
    Box(
        (if (sideways) Modifier.at(u, x + (w - 104) / 2, y - 20, 104, 104) else Modifier.at(u, x, y, w, 65))
            .clip(shape)
            .background(CHROME)
            .border(u * 4, EDGE, shape)
            .clickable(role = Role.Button, onClickLabel = action, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = hudStyle(u, if (sideways) 26 else 34, INK).copy(shadow = null),
            modifier = if (sideways) Modifier.rotate((360f - tilt) % 360f) else Modifier,
        )
    }
}

private fun Modifier.at(u: Dp, x: Int, y: Int, w: Int, h: Int) = offset(u * x, u * y).size(u * w, u * h)

private fun DrawScope.skinPart(skin: ImageBitmap, x: Int, y: Int, w: Int, h: Int, filter: ColorFilter? = null) {
    // The bitmap may be decoded at a different size than the design's 1152 px.
    val k = skin.width / SKIN_W
    drawImage(
        skin,
        srcOffset = IntOffset((x * k).roundToInt(), (y * k).roundToInt()),
        srcSize = IntSize((w * k).roundToInt(), (h * k).roundToInt()),
        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
        colorFilter = filter,
    )
}

@Composable
private fun Hit(u: Dp, x: Int, y: Int, w: Int, h: Int, label: String, onClick: () -> Unit) {
    Box(
        Modifier.at(u, x, y, w, h)
            .semantics { contentDescription = label }
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick),
    )
}

/** A button cut out of the skin that sinks into a grey hole while pressed. */
@Composable
private fun Press(
    skin: ImageBitmap, u: Dp, x: Int, y: Int, w: Int, h: Int, radius: Int,
    label: String, atY: Int, face: ImageBitmap? = null, onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Box(
        Modifier.at(u, x, atY, w, h)
            .semantics { contentDescription = label }
            .clip(RoundedCornerShape(u * radius))
            .clickable(source, indication = null, role = Role.Button, onClick = onClick),
    ) {
        // [face] replaces the artwork under the button, e.g. the video shutter.
        if (pressed || face != null) {
            val dim = if (pressed) ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(0.9f, 0.9f, 0.9f, 1f) }) else null
            if (pressed) Box(Modifier.fillMaxSize().background(Color(0xFF7F878D)))
            val sunk = if (pressed) Modifier.offset(y = u * 5).scale(0.93f) else Modifier
            Canvas(Modifier.fillMaxSize().then(sunk)) {
                val shape = Path().apply {
                    val r = CornerRadius(minOf(size.height / 2, radius * size.width / w))
                    addRoundRect(RoundRect(0f, 0f, size.width, size.height, r))
                }
                clipPath(shape) {
                    if (face == null) {
                        skinPart(skin, x, y, w, h, dim)
                    } else {
                        drawImage(face, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), colorFilter = dim)
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomSlider(skin: ImageBitmap, u: Dp, modifier: Modifier, zoom: Float, maxZoom: Float, onZoom: (Float) -> Unit) {
    val latest by rememberUpdatedState(onZoom)
    val zoomLabel = stringResource(R.string.a11y_zoom)
    Canvas(
        modifier
            .semantics { contentDescription = zoomLabel }
            .pointerInput(maxZoom) {
                val thumb = size.width * 154f / 355f
                fun value(x: Float) = 1f + ((x - thumb / 2) / (size.width - thumb)).coerceIn(0f, 1f) * (maxZoom - 1f)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    latest(value(down.position.x))
                    drag(down.id) {
                        latest(value(it.position.x))
                        it.consume()
                    }
                }
            },
    ) {
        val k = size.width / 355f
        drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF848B91), Color(0xFFA3A9AE))), cornerRadius = CornerRadius(size.height / 2))
        drawRect(Color(0xFF636A70), Offset(14 * k, 23 * k), DrawSize(size.width - 28 * k, 14 * k))
        val t = if (maxZoom > 1f) (zoom - 1f) / (maxZoom - 1f) else 0f
        val left = t * (355 - 154) * k
        val knob = Path().apply { addRoundRect(RoundRect(left, 2 * k, left + 154 * k, 58 * k, CornerRadius(28 * k))) }
        clipPath(knob) {
            val src = skin.width / SKIN_W
            drawImage(
                skin,
                srcOffset = IntOffset((227 * src).roundToInt(), (1329 * src).roundToInt()),
                srcSize = IntSize((154 * src).roundToInt(), (56 * src).roundToInt()),
                dstOffset = IntOffset(left.roundToInt(), (2 * k).roundToInt()),
                dstSize = IntSize((154 * k).roundToInt(), (56 * k).roundToInt()),
            )
        }
    }
}

@Composable
private fun FlashSwitch(skin: ImageBitmap, u: Dp, flash: Int, shift: Int, onClick: () -> Unit) {
    Canvas(Modifier.at(u, 935, 1339 + shift, 91, 46)) {
        drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF737A80), Color(0xFF9AA0A5))), cornerRadius = CornerRadius(size.height / 2))
    }
    Canvas(Modifier.at(u, 938 + (flash * 21.5f).roundToInt(), 1341 + shift, 42, 42)) {
        val circle = Path().apply { addOval(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height)) }
        clipPath(circle) { skinPart(skin, 938, 1341, 42, 42) }
    }
    // Larger than the drawn switch so it is easy to hit.
    Hit(u, 900, 1290 + shift, 165, 130, stringResource(FLASH_NAMES[flash]), onClick)
}

@Composable
private fun hudStyle(u: Dp, size: Int, color: Color = Color(0xFFE9EEEE), font: FontFamily = FontFamily.SansSerif): TextStyle {
    // Skin units, not user font scale: the text has to stay inside the drawn frame.
    val sp = with(LocalDensity.current) { (u * size).toSp() }
    return TextStyle(
        color = color, fontSize = sp, lineHeight = sp * 1.15f, fontWeight = FontWeight.Bold, fontFamily = font,
        textAlign = TextAlign.Center, shadow = Shadow(Color(0xBB000000), Offset(1f, 2f), 3f),
    )
}

/** Live picture plus the on-screen display. Nothing drawn here is saved. */
@Composable
private fun Viewfinder(
    u: Dp, modifier: Modifier, frame: Bitmap?, front: Boolean, video: Boolean, recording: Boolean,
    zoom: Float, ratio: String, exposure: String, tilt: Int, hud: Boolean, onFocus: (Float, Float) -> Unit,
) {
    val picture by rememberUpdatedState(frame)
    val mirrored by rememberUpdatedState(front)
    val focus by rememberUpdatedState(onFocus)
    val videoLabel = stringResource(R.string.video_mode)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            now = System.currentTimeMillis()
        }
    }
    LaunchedEffect(recording) {
        seconds = 0
        while (recording) {
            delay(1_000)
            seconds++
        }
    }
    BoxWithConstraints(
        modifier
            .clip(RoundedCornerShape(u * 24))
            .background(Color(0xFF0B1114))
            .pointerInput(Unit) {
                detectTapGestures { tap ->
                    val bmp = picture ?: return@detectTapGestures
                    // The picture is fitted, so remove the side bars first.
                    val scale = minOf(size.width.toFloat() / bmp.width, size.height.toFloat() / bmp.height)
                    val x = (tap.x - (size.width - bmp.width * scale) / 2) / (bmp.width * scale)
                    val y = (tap.y - (size.height - bmp.height * scale) / 2) / (bmp.height * scale)
                    if (x in 0f..1f && y in 0f..1f) focus(if (mirrored) 1f - x else x, y)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            Image(
                bitmap = frame.asImageBitmap(),
                contentDescription = stringResource(R.string.a11y_preview),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().scale(if (front) -1f else 1f, 1f),
            )
        }
        // Held sideways, the display is laid out as a landscape screen and turned upright.
        val sideways = tilt % 180 != 0
        val hudW = if (sideways) maxHeight else maxWidth
        val hudH = if (sideways) maxWidth else maxHeight
        Box(Modifier.requiredSize(hudW, hudH).rotate((360f - tilt) % 360f).padding(u * 34)) {
            if (hud) Canvas(Modifier.fillMaxSize()) {
                val k = (u * 1f).toPx()
                val grey = Color(0xCCB8C1C0)
                fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color = grey, width: Float = 5f) =
                    drawLine(color, Offset(x1, y1), Offset(x2, y2), width * k)
                for ((x, dx) in listOf(0f to 1, size.width to -1)) {
                    for ((y, dy) in listOf(0f to 1, size.height to -1)) {
                        line(x, y, x + 80 * k * dx, y)
                        line(x, y, x, y + 86 * k * dy)
                    }
                }
                val cx = size.width / 2
                val cy = size.height / 2
                for (i in 0 until 11) {
                    val x = cx + (i - 5) * 15 * k
                    line(x, (if (i == 6) 52 else 28) * k, x, 62 * k, Color(0xFFE9EEEE).copy(alpha = if (i < 7) 0.85f else 0.4f), 7f)
                }
                for (dx in listOf(-1, 1)) {
                    for (dy in listOf(-1, 1)) {
                        val x = cx + 59 * k * dx
                        val y = cy + 44 * k * dy
                        line(x, y, x - 26 * k * dx, y)
                        line(x, y, x, y - 26 * k * dy)
                    }
                }
                line(cx - 21 * k, cy, cx + 21 * k, cy)
                line(cx, cy - 21 * k, cx, cy + 21 * k)
            }
            val white = hudStyle(u, 32)
            // The recording timer stays even with the overlay off.
            if (hud || recording) BasicText(
                when {
                    recording -> "● REC %02d:%02d".format(Locale.US, seconds / 60, seconds % 60)
                    video -> "● STBY\n$videoLabel"
                    else -> "● REC"
                },
                style = hudStyle(u, 40, Color(0xFFFF493E)).copy(textAlign = TextAlign.Start),
                modifier = Modifier.align(Alignment.TopStart).padding(u * 28),
            )
            if (!hud) return@Box
            Column(Modifier.align(Alignment.TopEnd).padding(u * 28), horizontalAlignment = Alignment.End) {
                Row(horizontalArrangement = Arrangement.spacedBy(u * 34)) {
                    BasicText("FINE\n0.3MP", style = white)
                    BasicText("ZOOM\n" + String.format(Locale.US, "%.1fX", zoom), style = white)
                }
                Spacer(Modifier.height(u * 26))
                Box(Modifier.clip(RoundedCornerShape(u * 7)).background(Color(0xFFE7ECEB)).padding(horizontal = u * 8)) {
                    BasicText("AWB", style = hudStyle(u, 30, Color(0xFF14191B)).copy(shadow = null))
                }
            }
            BasicText(
                "EV $exposure    ISO 100\n$ratio",
                style = white.copy(textAlign = TextAlign.Start),
                modifier = Modifier.align(Alignment.BottomStart).padding(u * 28),
            )
            BasicText(
                SimpleDateFormat("MMM dd yyyy\nHH:mm", Locale.US).format(Date(now)).uppercase(Locale.US),
                style = hudStyle(u, 38, Color(0xFFFF7834), FontFamily.Monospace).copy(textAlign = TextAlign.End),
                modifier = Modifier.align(Alignment.BottomEnd).padding(u * 28),
            )
        }
    }
}

@Composable
private fun Status(u: Dp, y: Int, busy: String?, message: Pair<String, Int>) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(message) {
        if (message.second > 0) {
            visible = true
            delay(1_300)
            visible = false
        }
    }
    val text = busy ?: message.first.takeIf { visible } ?: return
    Box(Modifier.at(u, 0, y, 1152, 80), contentAlignment = Alignment.Center) {
        BasicText(
            text,
            style = hudStyle(u, 30, Color(0xFFEAFAFF)),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xCC12252A))
                .border(1.dp, Color(0xFF6CE9F4), RoundedCornerShape(50))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}
