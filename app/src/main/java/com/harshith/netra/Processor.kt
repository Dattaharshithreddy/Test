package com.harshith.netra

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.BufferedOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Turns a captured burst into a finished JPEG (and optional DNG) in the gallery. */
class Processor(private val ctx: Context) {

    /** All values 0..100, 50 = default look. */
    class Settings(val sharp: Int, val nr: Int, val color: Int, val hdr: Int, val blur: Int)

    class Outcome(val uri: Uri?, val message: String, val ms: Long, val info: String = "")

    private val exec = Executors.newSingleThreadExecutor()

    fun submit(job: BurstJob, st: Settings, stage: (String) -> Unit, done: (Outcome) -> Unit) {
        exec.execute {
            val t0 = SystemClock.elapsedRealtime()
            val out = try {
                run(job, st, stage, t0)
            } catch (e: Throwable) {
                Log.e(TAG, "process", e)
                Outcome(null, "Processing failed: ${e.javaClass.simpleName} ${e.message ?: ""}", 0)
            } finally {
                Native.release(job.handle)
                try {
                    job.rawImage?.close()
                } catch (_: Exception) {
                }
            }
            done(out)
        }
    }

    /** Saves a finished full-resolution JPEG that came straight from the camera. */
    fun saveJpeg(jpeg: ByteArray, info: String, done: (Outcome) -> Unit) {
        exec.execute {
            val out = try {
                val name = "NETRA_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + "_FULL"
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Netra")
                    put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri == null) Outcome(null, "Could not create the photo file", 0)
                else {
                    resolver.openOutputStream(uri)!!.use { it.write(jpeg) }
                    try {
                        resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                            val ex = ExifInterface(pfd.fileDescriptor)
                            ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Netra Camera")
                            ex.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, info)
                            ex.saveAttributes()
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "exif", e)
                    }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    Outcome(uri, "", 0, info)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "saveJpeg", e)
                Outcome(null, "Saving failed: ${e.javaClass.simpleName} ${e.message ?: ""}", 0)
            }
            done(out)
        }
    }

    private fun run(job: BurstJob, st: Settings, stage: (String) -> Unit, t0: Long): Outcome {
        val sharp = 0.7f * st.sharp / 50f
        val nr = st.nr / 100f
        val sat = 0.90f + 0.36f * st.color / 100f
        val sh = 0.6f * st.hdr / 100f
        // gain, autoBright, shadows, contrast, saturation, sharpen, lumaNR, chromaPasses
        val params = when (job.spec.mode) {
            Mode.PHOTO -> floatArrayOf(job.exposureGain, 0f, sh, 0.10f, sat, sharp, nr, 2f)
            Mode.PORTRAIT -> floatArrayOf(job.exposureGain, 0f, sh * 0.8f, 0.08f, sat, sharp * 0.85f, nr, 2f)
            Mode.NIGHT -> floatArrayOf(job.exposureGain, 1f, maxOf(sh, 0.3f) + 0.2f, 0.08f, sat, sharp * 0.7f, minOf(1f, nr + 0.25f), 2f)
            Mode.PRO -> floatArrayOf(1f, 0f, sh * 0.5f, 0.08f, sat, sharp, nr, 2f)
        }
        stage(if (job.frames > 1) "Merging ${job.frames} frames" else "Processing")
        if (!Native.process(job.handle, params)) return Outcome(null, "Processing failed (not enough memory)", 0)
        val info = "${job.spec.mode} ISO ${job.iso} 1/${(1e9 / job.expNs).toInt()}s, " + Native.info(job.handle) +
                ", tune ${st.sharp}/${st.nr}/${st.color}/${st.hdr}"
        Log.i(TAG, info)

        var note = ""
        if (job.spec.mode == Mode.PORTRAIT) {
            stage("Finding the subject")
            note = try {
                portrait(job, st)
            } catch (e: Throwable) {
                Log.e(TAG, "portrait", e)
                "Background blur failed, saved without it"
            }
        }

        stage("Saving")
        val w = job.width and 1.inv()
        val h = job.height and 1.inv()
        val nv21 = ByteArray(w * h * 3 / 2)
        Native.toNV21(job.handle, nv21)
        val name = "NETRA_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Netra")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return Outcome(null, "Could not create the photo file", 0)
        try {
            resolver.openOutputStream(uri)!!.use { os ->
                BufferedOutputStream(os, 1 shl 16).use {
                    YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 96, it)
                }
            }
            writeExif(uri, job, info)
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)

        val raw = job.rawImage
        val res = job.result
        if (raw != null && res != null) {
            try {
                val dv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$name.dng")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Netra")
                }
                val du = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, dv)
                if (du != null) {
                    resolver.openOutputStream(du)!!.use { os ->
                        DngCreator(job.chars, res).use { dng ->
                            dng.setOrientation(exifOrientation(job.spec.jpegOrientation))
                            dng.writeImage(os, raw)
                        }
                    }
                    note = if (note.isEmpty()) "RAW saved too" else "$note. RAW saved too"
                }
            } catch (e: Throwable) {
                Log.e(TAG, "dng", e)
                note = if (note.isEmpty()) "RAW file failed" else "$note. RAW file failed"
            }
        }
        val ms = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "done in $ms ms")
        return Outcome(uri, note, ms, "$info, ${ms / 1000.0}s")
    }

    private fun portrait(job: BurstJob, st: Settings): String {
        val scale = 4
        val w = job.width and 1.inv()
        val h = job.height and 1.inv()
        val pw = w / scale
        val ph = h / scale
        val px = IntArray(pw * ph)
        Native.preview(job.handle, scale, px)
        var bmp = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
        val rot = job.spec.jpegOrientation
        if (rot != 0) {
            bmp = Bitmap.createBitmap(bmp, 0, 0, pw, ph, Matrix().apply { postRotate(rot.toFloat()) }, true)
        }
        val seg = Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build()
        )
        val mask = try {
            Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS)
        } finally {
            seg.close()
        }
        val mw = mask.width
        val mh = mask.height
        val buf = mask.buffer
        buf.rewind()
        val fb = buf.asFloatBuffer()
        val up = FloatArray(mw * mh)
        fb.get(up, 0, minOf(up.size, fb.remaining()))

        // Rotate the upright mask back into sensor orientation.
        val out = FloatArray(pw * ph)
        var sum = 0.0
        for (y in 0 until ph) {
            val v = (y + 0.5f) / ph
            for (x in 0 until pw) {
                val u = (x + 0.5f) / pw
                val uu: Float
                val vv: Float
                when (rot) {
                    90 -> { uu = 1f - v; vv = u }
                    180 -> { uu = 1f - u; vv = 1f - v }
                    270 -> { uu = v; vv = 1f - u }
                    else -> { uu = u; vv = v }
                }
                val mx = (uu * mw).toInt().coerceIn(0, mw - 1)
                val my = (vv * mh).toInt().coerceIn(0, mh - 1)
                val m = up[my * mw + mx]
                out[y * pw + x] = m
                sum += m
            }
        }
        val coverage = sum / (pw * ph)
        if (coverage < 0.015) return "No person found, saved without background blur"
        val radius = 0.004f + 0.012f * st.blur / 100f
        Native.bokeh(job.handle, out, pw, ph, radius, 6f)
        return ""
    }

    private fun exifOrientation(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun writeExif(uri: Uri, job: BurstJob, info: String) {
        try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val ex = ExifInterface(pfd.fileDescriptor)
                ex.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(job.spec.jpegOrientation).toString())
                ex.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                ex.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Netra Camera")
                ex.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, info)
                val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                ex.setAttribute(ExifInterface.TAG_DATETIME, now)
                ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
                ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (job.expNs / 1e9).toString())
                ex.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, job.iso.toString())
                val r = job.result
                val ap = r?.get(CaptureResult.LENS_APERTURE)
                    ?: job.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
                if (ap != null) ex.setAttribute(ExifInterface.TAG_F_NUMBER, ap.toString())
                val fl = r?.get(CaptureResult.LENS_FOCAL_LENGTH)
                    ?: job.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                if (fl != null) ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(fl * 1000).toInt()}/1000")
                ex.saveAttributes()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "exif", e)
        }
    }

    companion object {
        private const val TAG = "NetraProcessor"
    }
}
