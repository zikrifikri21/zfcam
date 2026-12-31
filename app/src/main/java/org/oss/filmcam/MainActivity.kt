package org.oss.filmcam

import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.exifinterface.media.ExifInterface
import kotlin.concurrent.thread

/**
 * ponytail: one Activity wiring CameraX and saving, UI in CameraScreen.kt. No
 * navigation, DI or view models until a second screen shows up.
 */
class MainActivity : ComponentActivity() {

    var imageCapture: ImageCapture? = null

    val video by lazy { VideoRecorder(applicationContext) }
    /** Bumped each time a photo lands in the gallery. */
    var saved by mutableIntStateOf(0)
        private set
    var recording by mutableStateOf(false)
        private set

    /** Photos still being developed; drives the viewfinder status. */
    var developing by mutableIntStateOf(0)
        private set
    /** Message for the on-screen status pill; the counter makes repeats show again. */
    var notice by mutableStateOf("" to 0)
        private set

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) recreate()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FilmEffect.mode = getPreferences(MODE_PRIVATE).getInt("effect", FilmEffect.AUTO)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestCameraPermission.launch(android.Manifest.permission.CAMERA)
        }

        setContent { CameraScreen(this) }
    }

    fun startRecording(fourThree: Boolean, rotation: Int) {
        val audio = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        recording = video.start(fourThree, rotation, audio)
        if (!recording) show(getString(R.string.recording_failed))
    }

    fun stopRecording() {
        if (!recording) return
        recording = false
        show(getString(if (video.stop()) R.string.video_saved else R.string.save_failed))
    }

    override fun onPause() {
        stopRecording()
        if (shotWanted) { // no frame came: drop the shot instead of taking it on return
            shotWanted = false
            developing--
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun show(text: String) {
        notice = text to notice.second + 1
    }

    @Volatile
    private var shotWanted = false

    /** Called for every camera frame; turns the next one into the photo when the shutter asked for it. */
    fun offerFrame(photo: () -> Bitmap) {
        if (!shotWanted) return
        shotWanted = false
        val picture = photo()
        develop("ZFCAM") { picture }
    }

    /**
     * The photo comes from the preview stream, as in the reference app, so it has the same exposure
     * as the viewfinder. Only a flash shot needs the camera's still mode.
     */
    fun capturePhoto(withFlash: Boolean) {
        if (!withFlash) {
            if (shotWanted) return
            developing++
            shotWanted = true
            return
        }
        val capture = imageCapture ?: return
        capture.flashMode = ImageCapture.FLASH_MODE_ON
        developing++
        capture.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    develop("ZFCAM") {
                        image.use { rotate(it.toBitmap(), it.imageInfo.rotationDegrees.toFloat()) }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    exception.printStackTrace()
                    finishDeveloping(false)
                }
            },
        )
    }

    fun applyEffectAndSave(uri: Uri) {
        developing++
        develop("ZFCAM_IMPORT", { exifLight(uri) }) { decodeUpright(uri)?.let(::cropToPhoto) }
    }

    /** Scene light of an imported photo; NaN when it carries no exposure data. */
    private fun exifLight(uri: Uri): Float = runCatching {
        contentResolver.openInputStream(uri)!!.use { stream ->
            val exif = ExifInterface(stream)
            sceneEv(
                exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).toFloat().takeIf { it > 0f },
                exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).toFloat(),
                exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0),
            )
        }
    }.getOrDefault(Float.NaN)

    private fun develop(prefix: String, light: () -> Float = { FilmEffect.sceneEv }, load: () -> Bitmap?) {
        thread {
            val saved = runCatching { load()?.let { FilmEffect.apply(it, still = true, light = light()).let { out -> save(out, prefix) } } }
                .onFailure { it.printStackTrace() }
                .getOrNull() == true
            runOnUiThread { finishDeveloping(saved) }
        }
    }

    private fun finishDeveloping(ok: Boolean) {
        developing--
        if (ok) saved++ else show(getString(R.string.save_failed))
    }

    private fun save(bitmap: Bitmap, prefix: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_${System.currentTimeMillis()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ZFCam")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return contentResolver.openOutputStream(uri)?.use {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
        } == true
    }

    /** The reference app centre-crops imports to 3:4 (4:3 for landscape pictures, unverified). */
    private fun cropToPhoto(b: Bitmap): Bitmap {
        val long = maxOf(b.width, b.height)
        val short = minOf(b.width, b.height)
        val l = minOf(long, short * 4 / 3)
        val s = minOf(short, long * 3 / 4)
        val w = if (b.width > b.height) l else s
        val h = if (b.width > b.height) s else l
        return Bitmap.createBitmap(b, (b.width - w) / 2, (b.height - h) / 2, w, h)
    }

    private fun decodeUpright(uri: Uri): Bitmap? {
        val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
        // Some pickers strip the EXIF orientation; MediaStore's own column (degrees)
        // usually survives, so it wins when present.
        val fromStore = runCatching {
            contentResolver.query(uri, arrayOf(MediaStore.Images.Media.ORIENTATION), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getInt(0).toFloat() else null }
        }.getOrNull()
        val fromExif = contentResolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees.toFloat() }
        return rotate(decoded, fromStore ?: fromExif ?: 0f)
    }

    fun rotate(bitmap: Bitmap, degrees: Float): Bitmap =
        if (degrees == 0f) bitmap
        else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true,
        )
}
