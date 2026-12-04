package com.harshith.netra

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Mode { PHOTO, PORTRAIT, NIGHT, PRO }

class Lens(val id: String, val front: Boolean, val eqFocal: Float, var label: String)

class ShotSpec(val mode: Mode, val wantRaw: Boolean, val jpegOrientation: Int)

/** Everything the processor needs once a burst has been captured. */
class BurstJob(
    val handle: Long,
    val width: Int,
    val height: Int,
    val frames: Int,
    val spec: ShotSpec,
    val result: TotalCaptureResult?,
    val rawImage: Image?,
    val chars: CameraCharacteristics,
    val exposureGain: Float,
    val front: Boolean,
    val iso: Int,
    val expNs: Long
)

class CameraController(
    private val activity: Activity,
    private val texture: TextureView,
    private val cb: Callback
) {
    interface Callback {
        fun onOpened()
        fun onPreviewInfo(iso: Int, expNs: Long)
        fun onStatus(msg: String)
        fun onShotProgress(got: Int, total: Int)
        fun onShotCaptured(job: BurstJob)
        fun onShotFailed(msg: String)
        fun onHiResCaptured(jpeg: ByteArray, spec: ShotSpec, iso: Int, expNs: Long)
    }

    private val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    var lenses: List<Lens> = emptyList()
        private set
    var current: Lens? = null
        private set
    var chars: CameraCharacteristics? = null
        private set

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSize = Size(1440, 1080)
    var yuvSize = Size(1440, 1080)
        private set
    private var rawSize: Size? = null
    private var rawActive = false

    // Full-resolution (50MP-class) single-shot mode, when the phone offers it to other apps.
    private var jpegReader: ImageReader? = null
    var hiResSize: Size? = null
        private set
    private var hiResPixelMode = false
    private var hiResActive = false
    @Volatile var hiResEnabled = false
    val hiResSupported: Boolean get() = hiResSize != null
    private var triedSmallYuv = false

    @Volatile var rawEnabled = false
    @Volatile var lastResult: TotalCaptureResult? = null

    // User controls (read on the camera thread when requests are built).
    @Volatile var manualIso: Int? = null
    @Volatile var manualExpNs: Long? = null
    @Volatile var manualFocus: Float? = null
    @Volatile var awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
    @Volatile var evIndex = 0
    @Volatile var zoom = 1f
    private var afRegion: MeteringRectangle? = null
    private var lastInfoAt = 0L

    private class ActiveBurst(
        val handle: Long, val total: Int, val spec: ShotSpec, val manual: Boolean,
        val iso: Int, val expNs: Long, val gain: Float, val wantRaw: Boolean
    ) {
        var got = 0
        var failed = 0
        var result: TotalCaptureResult? = null
        var rawImage: Image? = null
        var waitingAf = false
        var afDeadline = 0L
        var afTriggered = false
        var fired = false
        var hiRes = false
        var jpeg: ByteArray? = null
        var done = false
        var timeout: Runnable? = null
    }

    private var burst: ActiveBurst? = null

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        if (thread != null) return
        val t = HandlerThread("netra-camera").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        if (lenses.isEmpty()) lenses = enumerate()
    }

    fun stop() {
        val h = handler ?: return
        h.post { closeInternal() }
        thread?.quitSafely()
        try {
            thread?.join(1500)
        } catch (_: InterruptedException) {
        }
        thread = null
        handler = null
    }

    private fun enumerate(): List<Lens> {
        val out = ArrayList<Lens>()
        try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
                if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                if (map.getOutputSizes(ImageFormat.YUV_420_888).isNullOrEmpty()) continue
                val facing = c.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing == CameraMetadata.LENS_FACING_EXTERNAL) continue
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
                val ss = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val diag = if (ss != null) sqrt(ss.width * ss.width + ss.height * ss.height) else 7f
                out.add(Lens(id, facing == CameraMetadata.LENS_FACING_FRONT, f * 43.27f / diag, ""))
            }
        } catch (e: Exception) {
            Log.e(TAG, "enumerate", e)
        }
        // The first back camera in the list is the main one by convention.
        val mainEq = out.firstOrNull { !it.front }?.eqFocal ?: 24f
        val seen = HashSet<String>()
        val result = ArrayList<Lens>()
        for (l in out) {
            if (l.front) {
                if (result.none { it.front }) {
                    l.label = "selfie"
                    result.add(l)
                }
                continue
            }
            val ratio = l.eqFocal / mainEq
            l.label = if (abs(ratio - 1f) < 0.12f) "1" else if (ratio < 1f) String.format("%.1f", ratio).trimStart('0') else String.format("%.0f", ratio)
            if (seen.add(l.label)) result.add(l)
        }
        return result
    }

    fun mainBackLens(): Lens? = lenses.firstOrNull { !it.front && it.label == "1" } ?: lenses.firstOrNull { !it.front }
    fun frontLens(): Lens? = lenses.firstOrNull { it.front }

    fun open(lens: Lens) {
        handler?.post { openInternal(lens) }
    }

    @SuppressLint("MissingPermission")
    private fun openInternal(lens: Lens) {
        closeInternal()
        try {
            val c = manager.getCameraCharacteristics(lens.id)
            chars = c
            current = lens
            zoom = 1f
            afRegion = null
            triedSmallYuv = false
            pickSizes(c)
            manager.openCamera(lens.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(rawEnabled && rawSize != null)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device == d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device == d) device = null
                    cb.onStatus("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            Log.e(TAG, "open", e)
            cb.onStatus("Cannot open camera: ${e.message}")
        }
    }

    private fun pickSizes(c: CameraCharacteristics) {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val yuv = map.getOutputSizes(ImageFormat.YUV_420_888).filter { it.width % 2 == 0 && it.height % 2 == 0 }
        fun is43(s: Size) = abs(s.width.toFloat() / s.height - 4f / 3f) < 0.02f
        val limit = 16_500_000L
        yuvSize = yuv.filter { is43(it) && it.width.toLong() * it.height <= limit }.maxByOrNull { it.width * it.height }
            ?: yuv.filter { it.width.toLong() * it.height <= limit }.maxByOrNull { it.width * it.height }
            ?: yuv.first()
        val aspect = yuvSize.width.toFloat() / yuvSize.height
        val prev = map.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1440, 1080))
        previewSize = prev.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { it.width * it.height } ?: Size(1440, 1080)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        rawSize = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW))
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height } else null

        // Largest JPEG clearly above the normal (binned) size: either listed directly,
        // or in the sensor's maximum-resolution mode.
        fun area(z: Size) = z.width.toLong() * z.height
        val floor = max(20_000_000L, area(yuvSize) * 2)
        var hi: Size? = null
        var pm = false
        val normal = ArrayList<Size>()
        map.getOutputSizes(ImageFormat.JPEG)?.let { normal.addAll(it) }
        map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.let { normal.addAll(it) }
        normal.filter { area(it) >= floor }.maxByOrNull { area(it) }?.let { hi = it }
        if (Build.VERSION.SDK_INT >= 31) {
            val mm = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            if (mm != null) {
                val list = ArrayList<Size>()
                mm.getOutputSizes(ImageFormat.JPEG)?.let { list.addAll(it) }
                mm.getHighResolutionOutputSizes(ImageFormat.JPEG)?.let { list.addAll(it) }
                val best = list.filter { area(it) >= floor }.maxByOrNull { area(it) }
                val cur = hi
                if (best != null && (cur == null || area(best) > area(cur))) {
                    hi = best
                    pm = true
                }
            }
        }
        hiResSize = hi
        hiResPixelMode = pm
    }

    val rawSupported: Boolean get() = rawSize != null
    val previewAspect: Float get() = yuvSize.width.toFloat() / yuvSize.height

    private fun createSession(rawWanted: Boolean) {
        val d = device ?: return
        val st = texture.surfaceTexture
        if (st == null) {
            cb.onStatus("Preview surface not ready")
            return
        }
        val hs = hiResSize
        val hi = hiResEnabled && hs != null
        val withRaw = rawWanted && !hi
        try {
            session?.close()
            session = null
            yuvReader?.close()
            yuvReader = null
            rawReader?.close()
            rawReader = null
            jpegReader?.close()
            jpegReader = null
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.release()
            val ps = Surface(st)
            previewSurface = ps
            val outs = arrayListOf(OutputConfiguration(ps))
            if (hi && hs != null) {
                val jr = ImageReader.newInstance(hs.width, hs.height, ImageFormat.JPEG, 2)
                jr.setOnImageAvailableListener({ onJpeg(it) }, handler)
                jpegReader = jr
                val oc = OutputConfiguration(jr.surface)
                if (hiResPixelMode && Build.VERSION.SDK_INT >= 31)
                    oc.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                outs.add(oc)
            } else {
                val yr = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 5)
                yr.setOnImageAvailableListener({ onYuv(it) }, handler)
                yuvReader = yr
                outs.add(OutputConfiguration(yr.surface))
                val rs = rawSize
                if (withRaw && rs != null) {
                    val rr = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2)
                    rr.setOnImageAvailableListener({ onRaw(it) }, handler)
                    rawReader = rr
                    outs.add(OutputConfiguration(rr.surface))
                }
            }
            val h = handler!!
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outs, Executor { h.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device == null) return
                        session = s
                        hiResActive = hi
                        rawActive = withRaw && rawReader != null
                        startPreview()
                        cb.onOpened()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (hi) {
                            hiResEnabled = false
                            hiResSize = null
                            cb.onStatus("This phone does not let other apps use the full-resolution mode")
                            createSession(rawWanted)
                        } else if (withRaw) {
                            rawEnabled = false
                            cb.onStatus("RAW is not available with this lens")
                            createSession(false)
                        } else if (!triedSmallYuv) {
                            triedSmallYuv = true
                            val c = chars ?: return
                            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
                            val small = map.getOutputSizes(ImageFormat.YUV_420_888)
                                .filter { it.width <= 1920 && it.height <= 1440 && it.width % 2 == 0 && it.height % 2 == 0 }
                                .maxByOrNull { it.width * it.height }
                            if (small != null) {
                                yuvSize = small
                                cb.onStatus("Full-size capture not available, using ${small.width}x${small.height}")
                                createSession(false)
                            } else cb.onStatus("Camera session failed")
                        } else cb.onStatus("Camera session failed")
                    }
                })
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            Log.e(TAG, "createSession", e)
            if (hi) {
                hiResEnabled = false
                hiResSize = null
                cb.onStatus("Full-resolution mode failed to start")
                createSession(rawWanted)
            } else cb.onStatus("Camera session error: ${e.message}")
        }
    }

    /** Re-create the session after the RAW toggle changed. */
    fun reconfigure() {
        handler?.post {
            if (device != null && burst == null) createSession(rawEnabled && rawSize != null)
        }
    }

    private fun closeInternal() {
        burst?.let { b ->
            b.done = true
            b.timeout?.let { handler?.removeCallbacks(it) }
            b.rawImage?.close()
            Native.release(b.handle)
            cb.onShotFailed("Capture cancelled")
        }
        burst = null
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
        yuvReader?.close()
        yuvReader = null
        rawReader?.close()
        rawReader = null
        jpegReader?.close()
        jpegReader = null
        hiResActive = false
        previewSurface?.release()
        previewSurface = null
        lastResult = null
    }

    // ------------------------------------------------------------------ requests

    private fun has(key: CameraCharacteristics.Key<IntArray>, value: Int): Boolean =
        chars?.get(key)?.contains(value) == true

    val manualCapable: Boolean
        get() = has(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

    val hasAf: Boolean
        get() = (chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f &&
                has(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

    private fun applyCommon(b: CaptureRequest.Builder, preview: Boolean) {
        val c = chars ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        // focus
        val mf = manualFocus
        val region = afRegion
        if (!hasAf) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        } else if (mf != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf)
        } else if (region != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        // white balance
        if (has(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, awbMode))
            b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
        // exposure
        val mi = manualIso
        val me = manualExpNs
        if (mi != null && me != null && manualCapable) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            if (preview && me > 66_000_000L) {
                // keep the viewfinder fluid: show the same brightness with a shorter exposure
                val maxIso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: 3200
                val iso = min(maxIso.toLong(), mi.toLong() * me / 66_000_000L).toInt()
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 66_000_000L)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            } else {
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, me)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, mi)
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
            if (region != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        }
        val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        if (zr != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(zr.lower, zr.upper))
        if (has(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            val now = SystemClock.elapsedRealtime()
            if (now - lastInfoAt > 300) {
                lastInfoAt = now
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                if (iso != null && exp != null) {
                    val boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
                    cb.onPreviewInfo(iso * boost / 100, exp)
                }
            }
            val b = burst
            if (b != null && b.waitingAf && !b.fired) {
                val st = result.get(CaptureResult.CONTROL_AF_STATE)
                if (st == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    st == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED || now > b.afDeadline
                ) {
                    b.waitingAf = false
                    fire(b)
                }
            }
        }
    }

    private fun startPreview(trigger: Int? = null) {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyCommon(b, true)
            s.setRepeatingRequest(b.build(), previewCb, handler)
            if (trigger != null) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
                s.capture(b.build(), null, handler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startPreview", e)
        }
    }

    /** Push changed manual controls / zoom into the running preview. */
    fun refresh() {
        handler?.post { if (burst == null) startPreview() }
    }

    private val resetAf = Runnable {
        afRegion = null
        if (burst == null) startPreview(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
    }

    /** nx, ny: tap position as a 0..1 fraction of the (portrait) preview. */
    fun focusAt(nx: Float, ny: Float) {
        handler?.post {
            val c = chars ?: return@post
            if (burst != null) return@post
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val front = current?.front == true
            // map the portrait view point back into sensor coordinates
            val (sx, sy) = when (so) {
                90 -> Pair(ny, 1f - nx)
                270 -> if (front) Pair(1f - ny, 1f - nx) else Pair(1f - ny, nx)
                180 -> Pair(1f - nx, 1f - ny)
                else -> Pair(nx, ny)
            }
            val half = (active.width() * 0.07f).toInt()
            val cx = (sx * active.width()).toInt().coerceIn(half, active.width() - half)
            val cy = (sy * active.height()).toInt().coerceIn(half, active.height() - half)
            afRegion = MeteringRectangle(Rect(cx - half, cy - half, cx + half, cy + half), MeteringRectangle.METERING_WEIGHT_MAX)
            handler?.removeCallbacks(resetAf)
            if (hasAf && manualFocus == null) startPreview(CameraMetadata.CONTROL_AF_TRIGGER_START) else startPreview()
            handler?.postDelayed(resetAf, 5000)
        }
    }

    // ------------------------------------------------------------------ capture

    fun takePicture(spec: ShotSpec) {
        handler?.post {
            try {
                takeInternal(spec)
            } catch (e: Exception) {
                Log.e(TAG, "takePicture", e)
                burst?.let { finish(it) }
                cb.onShotFailed("Capture error: ${e.message}")
            }
        }
    }

    private fun takeInternal(spec: ShotSpec) {
        val c = chars
        if (c == null || session == null || device == null) {
            cb.onShotFailed("Camera not ready")
            return
        }
        if (burst != null) return
        val last = lastResult
        if (hiResActive) {
            val hb = ActiveBurst(
                0L, 1, spec, false,
                manualIso ?: last?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                manualExpNs ?: last?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L, 1f, false
            )
            hb.hiRes = true
            burst = hb
            focusThenFire(hb)
            return
        }
        val pIso = last?.get(CaptureResult.SENSOR_SENSITIVITY)
        val pExp = last?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val boost = last?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        var manual = false
        var iso = pIso ?: 100
        var expNs = pExp ?: 10_000_000L
        var gain = 1f
        var frames: Int
        val mi = manualIso
        val me = manualExpNs
        if (spec.mode == Mode.PRO && mi != null && me != null && manualCapable) {
            manual = true
            iso = mi
            expNs = me
            frames = if (me >= 250_000_000L) 1 else 4
        } else if (manualCapable && pIso != null && pExp != null && isoRange != null && expRange != null) {
            manual = true
            val total = pExp.toDouble() * pIso * boost / 100.0  // ISO * ns
            var e = pExp.toDouble()
            var s = pIso * boost / 100.0
            when (spec.mode) {
                Mode.NIGHT -> {
                    // longest exposure a steady hand can hold, lowest ISO that still exposes fully
                    e = max(pExp.toDouble(), min(total / 400.0, 125_000_000.0))
                    s = total / e
                    frames = 12
                }
                Mode.PRO -> frames = 4
                else -> {
                    // In good light, under-expose to protect highlights (the engine lifts it back).
                    // In dim light that would only add grain, so expose fully and take more frames.
                    val dim = s >= 500.0
                    if (!dim) e /= 1.5
                    // prefer a faster shutter indoors, the merge pays for the extra ISO
                    if (!dim && e > 20_000_000.0) {
                        val f = min(1.6, min(e / 20_000_000.0, 500.0 / s))
                        if (f > 1.0) {
                            e /= f
                            s *= f
                        }
                    }
                    frames = if (dim) 8 else if (s <= 100.0) 4 else 6
                }
            }
            e = e.coerceIn(expRange.lower.toDouble(), expRange.upper.toDouble())
            s = s.coerceIn(isoRange.lower.toDouble(), isoRange.upper.toDouble())
            iso = s.toInt()
            expNs = e.toLong()
            gain = (total / (e * s)).toFloat().coerceIn(1f, 2.5f)
        } else {
            frames = when (spec.mode) {
                Mode.NIGHT -> 10
                Mode.PORTRAIT -> 5
                Mode.PRO -> 4
                else -> 6
            }
        }

        val handle = Native.create(yuvSize.width, yuvSize.height)
        if (handle == 0L) {
            cb.onShotFailed("Out of memory")
            return
        }
        val b = ActiveBurst(handle, frames, spec, manual, iso, expNs, gain, spec.wantRaw && rawActive)
        burst = b
        focusThenFire(b)
    }

    private fun focusThenFire(b: ActiveBurst) {
        if (hasAf && manualFocus == null && afRegion == null) {
            b.waitingAf = true
            b.afTriggered = true
            b.afDeadline = SystemClock.elapsedRealtime() + 1000
            startPreview(CameraMetadata.CONTROL_AF_TRIGGER_START)
        } else {
            fire(b)
        }
    }

    private fun fireHiRes(b: ActiveBurst) {
        val d = device
        val s = session
        val jr = jpegReader
        if (d == null || s == null || jr == null || b.done) {
            finish(b)
            return
        }
        b.fired = true
        try {
            val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            rb.addTarget(jr.surface)
            applyCommon(rb, false)
            if (hiResPixelMode && Build.VERSION.SDK_INT >= 31) {
                rb.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                // regions and zoom use a different coordinate system in this mode: keep it simple
                rb.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                rb.set(CaptureRequest.CONTROL_AE_REGIONS, null)
                if (chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null)
                    rb.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            }
            rb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            rb.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            rb.set(CaptureRequest.JPEG_ORIENTATION, b.spec.jpegOrientation)
            // one frame only, so let the phone do its best noise reduction here
            if (has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY))
                rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_HIGH_QUALITY))
                rb.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            s.capture(rb.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    b.result = result
                }

                override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    b.failed++
                    finish(b)
                }
            }, handler)
            val t = Runnable { finish(b) }
            b.timeout = t
            handler?.postDelayed(t, b.expNs / 1_000_000L + 10_000L)
        } catch (e: Exception) {
            Log.e(TAG, "fireHiRes", e)
            finish(b)
        }
    }

    private fun onJpeg(reader: ImageReader) {
        val img = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        } ?: return
        val b = burst
        if (b == null || b.done || !b.hiRes) {
            img.close()
            return
        }
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            b.jpeg = bytes
        } catch (e: Throwable) {
            Log.e(TAG, "jpeg", e)
        } finally {
            img.close()
        }
        finish(b)
    }

    private fun fire(b: ActiveBurst) {
        if (b.hiRes) {
            fireHiRes(b)
            return
        }
        val d = device
        val s = session
        val yr = yuvReader
        if (d == null || s == null || yr == null || b.done) {
            finish(b)
            return
        }
        b.fired = true
        try {
            val reqs = ArrayList<CaptureRequest>()
            for (i in 0 until b.total) {
                val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                rb.addTarget(yr.surface)
                val rr = rawReader
                if (i == 0 && b.wantRaw && rr != null) {
                    rb.addTarget(rr.surface)
                    rb.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
                applyCommon(rb, false)
                if (b.manual) {
                    rb.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    rb.set(CaptureRequest.SENSOR_EXPOSURE_TIME, b.expNs)
                    rb.set(CaptureRequest.SENSOR_SENSITIVITY, b.iso)
                } else {
                    rb.set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                rb.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                rb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                // Hand the engine clean, un-sharpened frames: it does the denoise and sharpening itself.
                val nr = CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
                when {
                    has(nr, CameraMetadata.NOISE_REDUCTION_MODE_OFF) -> rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                    has(nr, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) -> rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
                    has(nr, CameraMetadata.NOISE_REDUCTION_MODE_FAST) -> rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                }
                val em = CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES
                when {
                    has(em, CameraMetadata.EDGE_MODE_OFF) -> rb.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                    has(em, CameraMetadata.EDGE_MODE_FAST) -> rb.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
                }
                if (has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
                    rb.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                rb.setTag(i)
                reqs.add(rb.build())
            }
            s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (r.tag == 0 || b.result == null) b.result = result
                    checkDone(b)
                }

                override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    b.failed++
                    checkDone(b)
                }

                override fun onCaptureSequenceCompleted(ss: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
                    handler?.postDelayed({ finish(b) }, 2000)
                }
            }, handler)
            val t = Runnable { finish(b) }
            b.timeout = t
            handler?.postDelayed(t, b.total * (b.expNs / 1_000_000L + 300L) + 5000L)
        } catch (e: Exception) {
            Log.e(TAG, "fire", e)
            finish(b)
        }
    }

    private fun onYuv(reader: ImageReader) {
        val img = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        } ?: return
        val b = burst
        if (b == null || b.done) {
            img.close()
            return
        }
        try {
            val p = img.planes
            if (Native.addFrame(b.handle, p[0].buffer, p[0].rowStride, p[1].buffer, p[2].buffer, p[1].rowStride, p[1].pixelStride))
                b.got++
            else b.failed++
        } catch (e: Throwable) {
            Log.e(TAG, "addFrame", e)
            b.failed++
        } finally {
            img.close()
        }
        cb.onShotProgress(b.got, b.total)
        checkDone(b)
    }

    private fun onRaw(reader: ImageReader) {
        val img = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        } ?: return
        val b = burst
        if (b == null || b.done || b.rawImage != null) {
            img.close()
            return
        }
        b.rawImage = img
        checkDone(b)
    }

    private fun checkDone(b: ActiveBurst) {
        if (b.done) return
        if (b.got + b.failed >= b.total && b.result != null && (!b.wantRaw || b.rawImage != null)) finish(b)
    }

    private fun finish(b: ActiveBurst) {
        if (b.done) return
        b.done = true
        b.timeout?.let { handler?.removeCallbacks(it) }
        if (burst === b) burst = null
        if (b.afTriggered) startPreview(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL) else startPreview()
        if (b.hiRes) {
            val j = b.jpeg
            val r = b.result
            if (j != null) cb.onHiResCaptured(
                j, b.spec, r?.get(CaptureResult.SENSOR_SENSITIVITY) ?: b.iso,
                r?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: b.expNs
            ) else cb.onShotFailed("Full-resolution capture failed")
            return
        }
        val c = chars
        if (b.got == 0 || c == null) {
            b.rawImage?.close()
            Native.release(b.handle)
            cb.onShotFailed("No frames were captured")
            return
        }
        cb.onShotCaptured(
            BurstJob(
                b.handle, yuvSize.width, yuvSize.height, b.got, b.spec, b.result, b.rawImage, c,
                b.gain, current?.front == true, b.iso, b.expNs
            )
        )
    }

    companion object {
        private const val TAG = "NetraCamera"
    }
}
