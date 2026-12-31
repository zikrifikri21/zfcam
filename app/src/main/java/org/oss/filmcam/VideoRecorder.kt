package org.oss.filmcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore

/**
 * Records the already-filtered preview frames: they are drawn onto MediaRecorder's
 * input surface, which also takes care of microphone audio and MP4 muxing.
 * Frames go in through OpenGL: with a software Canvas the encoder dropped most of them.
 * Video frame rate equals the camera's rate in video mode (13 fps, as in the reference app).
 */
class VideoRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var gl: GlSurface? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var width = 0
    private var height = 0
    private var degrees = 0

    /** [rotation] is the clockwise turn that makes screen-aligned frames upright. */
    @Synchronized
    fun start(fourThree: Boolean, rotation: Int, audio: Boolean): Boolean {
        val short = if (fourThree) 480 else 360
        val sideways = rotation % 180 != 0
        width = if (sideways) 640 else short
        height = if (sideways) short else 640
        degrees = rotation
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "ZFCAM_${System.currentTimeMillis()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/ZFCam")
            }
            uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            file = context.contentResolver.openFileDescriptor(uri!!, "rw")
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            recorder = r
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(width, height)
            r.setVideoFrameRate(30)
            r.setVideoEncodingBitRate(4_000_000) // grain needs bits
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44_100)
                r.setAudioEncodingBitRate(96_000)
            }
            r.setOutputFile(file!!.fileDescriptor)
            r.prepare()
            r.start()
        }.onFailure {
            it.printStackTrace()
            release(keep = false)
        }.isSuccess
    }

    /** Called from the camera thread for every filtered frame. */
    @Synchronized
    fun frame(bitmap: Bitmap) {
        val surface = recorder?.surface ?: return
        val upright = if (degrees == 0) bitmap else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true,
        )
        runCatching { (gl ?: GlSurface(surface, width, height, FilmEffect.videoGrain()).also { gl = it }).draw(upright, FilmEffect.videoStd()) }
            .onFailure { it.printStackTrace() }
    }

    /** Returns true when a playable file was saved. */
    @Synchronized
    fun stop(): Boolean {
        val r = recorder ?: return false
        // stop() throws if no frame ever reached the encoder; that file is junk.
        val ok = runCatching { r.stop() }.isSuccess
        release(keep = ok)
        return ok
    }

    private fun release(keep: Boolean) {
        gl?.release()
        gl = null
        recorder?.release()
        recorder = null
        file?.close()
        file = null
        if (!keep) uri?.let { context.contentResolver.delete(it, null, null) }
        uri = null
    }
}
