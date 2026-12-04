package com.harshith.netra

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Callback {

    private lateinit var texture: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var statusView: TextView
    private lateinit var infoView: TextView
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var btnRaw: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnRes: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var proPanel: LinearLayout
    private lateinit var portraitPanel: LinearLayout

    private lateinit var cam: CameraController
    private lateinit var processor: Processor
    private lateinit var prefs: SharedPreferences
    private lateinit var orientationListener: OrientationEventListener
    private val sound = MediaActionSound()

    private var mode = Mode.PHOTO
    private var busy = false
    private var deviceOrientation = 0
    private var lastUri: Uri? = null
    private var lastInfo = ""
    private var askedPermission = false
    private var wantedLens: Lens? = null
    private var chipZoom = 1f

    // PRO panel widgets
    private var isoBar: SeekBar? = null
    private var isoVal: TextView? = null
    private var expBar: SeekBar? = null
    private var expVal: TextView? = null
    private var focusBar: SeekBar? = null
    private var focusVal: TextView? = null
    private var evBar: SeekBar? = null
    private var evVal: TextView? = null
    private var wbBtn: TextView? = null

    private val wbModes = listOf(
        CameraMetadata.CONTROL_AWB_MODE_AUTO to "AUTO",
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "SUN",
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "CLOUD",
        CameraMetadata.CONTROL_AWB_MODE_SHADE to "SHADE",
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "BULB",
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "TUBE"
    )
    private var wbIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLog()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("netra", Context.MODE_PRIVATE)

        texture = findViewById(R.id.texture)
        overlay = findViewById(R.id.overlay)
        statusView = findViewById(R.id.status)
        infoView = findViewById(R.id.info)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        btnRaw = findViewById(R.id.btnRaw)
        btnGrid = findViewById(R.id.btnGrid)
        btnRes = findViewById(R.id.btnRes)
        zoomRow = findViewById(R.id.zoomRow)
        modeRow = findViewById(R.id.modeRow)
        proPanel = findViewById(R.id.proPanel)
        portraitPanel = findViewById(R.id.portraitPanel)

        // 4:3 preview across the full width
        val pw = resources.displayMetrics.widthPixels
        val phh = pw * 4 / 3
        texture.layoutParams = texture.layoutParams.apply { height = phh }
        overlay.layoutParams = overlay.layoutParams.apply { height = phh }

        cam = CameraController(this, texture, this)
        processor = Processor(applicationContext)

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openIfReady()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }

        setupGestures()
        buildModeRow()
        buildProPanel()
        buildPortraitPanel()

        shutter.setOnClickListener { shoot() }
        findViewById<TextView>(R.id.btnFlip).apply {
            text = "FLIP"
            textSize = 11f
            setOnClickListener { flip() }
        }
        thumb.setOnClickListener { openLast() }
        thumb.setOnLongClickListener {
            if (lastInfo.isNotEmpty()) showShotInfo()
            true
        }
        btnRaw.setOnClickListener { toggleRaw() }
        btnRes.setOnClickListener { toggleRes() }
        overlay.grid = prefs.getBoolean("grid", false)
        btnGrid.isSelected = overlay.grid
        btnGrid.setOnClickListener {
            overlay.grid = !overlay.grid
            btnGrid.isSelected = overlay.grid
            styleChip(btnGrid)
            prefs.edit().putBoolean("grid", overlay.grid).apply()
        }
        styleChip(btnGrid)
        styleChip(btnRaw)
        findViewById<TextView>(R.id.btnTune).setOnClickListener { showTune() }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                deviceOrientation = ((o + 45) / 90 * 90) % 360
            }
        }
        try {
            sound.load(MediaActionSound.SHUTTER_CLICK)
        } catch (_: Exception) {
        }
        showCrashIfAny()
    }

    override fun onResume() {
        super.onResume()
        cam.start()
        orientationListener.enable()
        if (hasPermission()) openIfReady()
        else if (!askedPermission) {
            askedPermission = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        } else setStatus("Camera permission is needed")
    }

    override fun onPause() {
        orientationListener.disable()
        cam.stop()
        super.onPause()
    }

    override fun onDestroy() {
        sound.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (hasPermission()) {
            setStatus(null)
            openIfReady()
        } else setStatus("Camera permission is needed")
    }

    private fun hasPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun openIfReady() {
        if (!texture.isAvailable || !hasPermission()) return
        val lens = wantedLens ?: cam.mainBackLens() ?: cam.lenses.firstOrNull()
        if (lens == null) {
            setStatus("No camera found")
            return
        }
        wantedLens = lens
        cam.open(lens)
    }

    // ------------------------------------------------------------------ camera callbacks (camera thread)

    override fun onOpened() = runOnUiThread {
        buildZoomRow()
        syncProRanges()
        btnRaw.alpha = if (cam.rawSupported) 1f else 0.35f
        btnRaw.isSelected = cam.rawEnabled
        styleChip(btnRaw)
        syncRes()
    }

    override fun onPreviewInfo(iso: Int, expNs: Long) = runOnUiThread {
        infoView.text = "ISO $iso   ${fmtExp(expNs)}"
    }

    override fun onStatus(msg: String) = runOnUiThread { toast(msg) }

    override fun onShotProgress(got: Int, total: Int) = runOnUiThread {
        if (busy) setStatus("Hold still  $got/$total")
    }

    override fun onShotCaptured(job: BurstJob) {
        runOnUiThread { setStatus("Processing") }
        val st = Processor.Settings(
            prefs.getInt("sharp", 50), prefs.getInt("nr", 50), prefs.getInt("color", 50),
            prefs.getInt("hdr", 50), prefs.getInt("blur", 60)
        )
        processor.submit(job, st, { s -> runOnUiThread { if (busy) setStatus(s) } }) { out -> shotDone(out) }
    }

    override fun onHiResCaptured(jpeg: ByteArray, spec: ShotSpec, iso: Int, expNs: Long) {
        runOnUiThread { setStatus("Saving") }
        val sz = cam.hiResSize
        val info = "FULL ${sz?.width}x${sz?.height} ISO $iso ${fmtExp(expNs)}, single frame, phone processing"
        processor.saveJpeg(jpeg, info) { out -> shotDone(out) }
    }

    private fun shotDone(out: Processor.Outcome) = runOnUiThread {
        busy = false
        shutter.alpha = 1f
        setStatus(null)
        if (out.message.isNotEmpty()) toast(out.message)
        if (out.info.isNotEmpty()) lastInfo = out.info
        if (out.uri != null) {
            lastUri = out.uri
            loadThumb(out.uri)
        }
    }

    override fun onShotFailed(msg: String) = runOnUiThread {
        busy = false
        shutter.alpha = 1f
        setStatus(null)
        toast(msg)
    }

    // ------------------------------------------------------------------ actions

    private fun jpegOrientation(): Int {
        val so = cam.chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return if (cam.current?.front == true) (so - deviceOrientation + 360) % 360 else (so + deviceOrientation) % 360
    }

    private fun shoot() {
        if (busy || !hasPermission() || cam.current == null) return
        busy = true
        shutter.alpha = 0.4f
        setStatus("Hold still")
        try {
            sound.play(MediaActionSound.SHUTTER_CLICK)
        } catch (_: Exception) {
        }
        cam.takePicture(ShotSpec(mode, cam.rawEnabled, jpegOrientation()))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun flip() {
        if (busy) return
        val target = if (cam.current?.front == true) cam.mainBackLens() else cam.frontLens()
        if (target != null) {
            wantedLens = target
            chipZoom = 1f
            cam.open(target)
        }
    }

    private fun toggleRaw() {
        if (busy) return
        if (!cam.rawSupported) {
            toast("RAW is not available with this lens")
            return
        }
        if (cam.hiResEnabled) {
            toast("RAW works in the stacked mode, switch the resolution back first")
            return
        }
        cam.rawEnabled = !cam.rawEnabled
        btnRaw.isSelected = cam.rawEnabled
        styleChip(btnRaw)
        cam.reconfigure()
        if (cam.rawEnabled) toast("A RAW (DNG) file will be saved with each photo")
    }

    private fun megapixels(z: Size?): String =
        if (z == null) "" else "${((z.width.toLong() * z.height) / 1_000_000.0).roundToInt()}MP"

    private fun syncRes() {
        val on = cam.hiResEnabled && cam.hiResSupported
        btnRes.text = megapixels(if (on) cam.hiResSize else cam.yuvSize)
        btnRes.alpha = if (cam.hiResSupported) 1f else 0.35f
        btnRes.isSelected = on
        styleChip(btnRes)
    }

    private fun toggleRes() {
        if (busy) return
        if (!cam.hiResSupported) {
            toast("This lens only offers ${megapixels(cam.yuvSize)} to apps other than Samsung's camera")
            return
        }
        if (!cam.hiResEnabled && (mode == Mode.PORTRAIT || mode == Mode.NIGHT)) {
            toast("Full resolution works in PHOTO and PRO")
            return
        }
        cam.hiResEnabled = !cam.hiResEnabled
        if (cam.hiResEnabled) {
            if (cam.rawEnabled) {
                cam.rawEnabled = false
                btnRaw.isSelected = false
                styleChip(btnRaw)
            }
            chipZoom = 1f
            cam.zoom = 1f
            toast("${megapixels(cam.hiResSize)}: one frame, best in bright light. Switch back for stacking.")
        }
        syncRes()
        cam.reconfigure()
    }

    private fun openLast() {
        val u = lastUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            toast("No gallery app found")
        }
    }

    // Technical details of the last shot, for tuning and bug reports.
    private fun showShotInfo() {
        AlertDialog.Builder(this)
            .setTitle("Last photo")
            .setMessage(lastInfo)
            .setPositiveButton("Copy") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Netra shot", lastInfo))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun loadThumb(uri: Uri) {
        Thread {
            try {
                val bmp = contentResolver.loadThumbnail(uri, Size(256, 256), null)
                runOnUiThread { thumb.setImageBitmap(bmp) }
            } catch (e: Exception) {
                Log.w("Netra", "thumb", e)
            }
        }.start()
    }

    // ------------------------------------------------------------------ gestures

    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val range = cam.chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return true
                val z = (cam.zoom * d.scaleFactor).coerceIn(range.lower, minOf(range.upper, 10f))
                cam.zoom = z
                cam.refresh()
                infoView.text = String.format("%.1fx", z)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (busy) return true
                overlay.showFocus(e.x, e.y)
                cam.focusAt(e.x / overlay.width, e.y / overlay.height)
                return true
            }
        })
        overlay.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) tap.onTouchEvent(e)
            true
        }
    }

    // ------------------------------------------------------------------ UI building

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun styleChip(t: TextView) {
        t.setTextColor(if (t.isSelected) 0xFF111111.toInt() else 0xFFFFFFFF.toInt())
    }

    private fun chip(text: String): TextView = TextView(this, null, 0, R.style.Chip).apply {
        this.text = text
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
    }

    private fun buildModeRow() {
        modeRow.removeAllViews()
        for (m in Mode.values()) {
            val t = TextView(this).apply {
                text = m.name
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
                setOnClickListener { setMode(m) }
                tag = m
            }
            modeRow.addView(t)
        }
        setMode(mode)
    }

    private fun setMode(m: Mode) {
        if (busy) return
        val leavingPro = mode == Mode.PRO && m != Mode.PRO
        mode = m
        for (i in 0 until modeRow.childCount) {
            val t = modeRow.getChildAt(i) as TextView
            val sel = t.tag == m
            t.setTextColor(if (sel) 0xFFFFD54F.toInt() else 0xB3FFFFFF.toInt())
            t.paint.isFakeBoldText = sel
            t.invalidate()
        }
        proPanel.visibility = if (m == Mode.PRO) View.VISIBLE else View.GONE
        portraitPanel.visibility = if (m == Mode.PORTRAIT) View.VISIBLE else View.GONE
        if (leavingPro) resetManual()
        if ((m == Mode.PORTRAIT || m == Mode.NIGHT) && cam.hiResEnabled) {
            cam.hiResEnabled = false
            syncRes()
            cam.reconfigure()
            toast("${m.name} uses the stacked ${megapixels(cam.yuvSize)} mode")
        }
    }

    private fun resetManual() {
        cam.manualIso = null
        cam.manualExpNs = null
        cam.manualFocus = null
        cam.evIndex = 0
        cam.awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
        wbIndex = 0
        wbBtn?.text = "WB AUTO"
        isoVal?.text = "AUTO"
        expVal?.text = "AUTO"
        focusVal?.text = "AUTO"
        focusBar?.progress = 0
        syncProRanges()
        cam.refresh()
    }

    private fun slider(parent: LinearLayout, label: String, max: Int, onChange: (Int) -> Unit): Pair<SeekBar, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38))
        }
        val l = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val bar = SeekBar(this).apply {
            this.max = max
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val v = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.END
            setTextColor(0xFFFFD54F.toInt())
            layoutParams = LinearLayout.LayoutParams(dp(70), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) onChange(p)
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        row.addView(l)
        row.addView(bar)
        row.addView(v)
        parent.addView(row)
        return Pair(bar, v)
    }

    private fun isoRange(): Pair<Int, Int> {
        val r = cam.chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        return Pair(r?.lower ?: 50, r?.upper ?: 3200)
    }

    private fun expRange(): Pair<Long, Long> {
        val r = cam.chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val lo = maxOf(r?.lower ?: 125_000L, 125_000L)           // 1/8000 s
        val hi = minOf(r?.upper ?: 250_000_000L, 4_000_000_000L)  // 4 s
        return Pair(lo, maxOf(hi, lo * 2))
    }

    private fun currentAuto(): Pair<Int, Long> {
        val r = cam.lastResult
        return Pair(r?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 200, r?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_666_666L)
    }

    private fun buildProPanel() {
        proPanel.removeAllViews()
        slider(proPanel, "ISO", 100) { p ->
            if (!cam.manualCapable) return@slider toast("Manual exposure is not available with this lens")
            val (lo, hi) = isoRange()
            val iso = (lo * (hi.toDouble() / lo).pow(p / 100.0)).roundToInt()
            if (cam.manualExpNs == null) {
                val e = currentAuto().second
                cam.manualExpNs = e
                expVal?.text = fmtExp(e)
            }
            cam.manualIso = iso
            isoVal?.text = iso.toString()
            cam.refresh()
        }.also { isoBar = it.first; isoVal = it.second }
        slider(proPanel, "SHUTTER", 100) { p ->
            if (!cam.manualCapable) return@slider toast("Manual exposure is not available with this lens")
            val (lo, hi) = expRange()
            val e = (lo * (hi.toDouble() / lo).pow(p / 100.0)).toLong()
            if (cam.manualIso == null) {
                val i = currentAuto().first
                cam.manualIso = i
                isoVal?.text = i.toString()
            }
            cam.manualExpNs = e
            expVal?.text = fmtExp(e)
            cam.refresh()
        }.also { expBar = it.first; expVal = it.second }
        slider(proPanel, "FOCUS", 100) { p ->
            val minD = cam.chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (p == 0 || minD <= 0f) {
                cam.manualFocus = null
                focusVal?.text = "AUTO"
            } else {
                val t = (p - 1) / 99f
                val d = minD * (1f - t) * (1f - t)
                cam.manualFocus = d
                focusVal?.text = if (d < 0.05f) "FAR" else String.format("%.2f m", 1f / d)
            }
            cam.refresh()
        }.also { focusBar = it.first; focusVal = it.second }
        slider(proPanel, "BRIGHT", 100) { p ->
            val r = cam.chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return@slider
            val step = cam.chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f
            val idx = (r.lower + (r.upper - r.lower) * p / 100f).roundToInt()
            cam.evIndex = idx
            evVal?.text = String.format("%+.1f EV", idx * step)
            cam.refresh()
        }.also { evBar = it.first; evVal = it.second }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38))
        }
        val wb = chip("WB AUTO")
        wb.setOnClickListener {
            val avail = cam.chars?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
            for (k in 1..wbModes.size) {
                val i = (wbIndex + k) % wbModes.size
                if (avail.contains(wbModes[i].first)) {
                    wbIndex = i
                    break
                }
            }
            cam.awbMode = wbModes[wbIndex].first
            wb.text = "WB " + wbModes[wbIndex].second
            cam.refresh()
        }
        wbBtn = wb
        val auto = chip("RESET TO AUTO")
        auto.setOnClickListener { resetManual() }
        row.addView(wb)
        row.addView(auto)
        proPanel.addView(row)
        isoVal?.text = "AUTO"
        expVal?.text = "AUTO"
        focusVal?.text = "AUTO"
        evVal?.text = "+0.0 EV"
    }

    private fun syncProRanges() {
        val r = cam.chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        if (r != null && r.upper > r.lower) evBar?.progress = ((cam.evIndex - r.lower) * 100f / (r.upper - r.lower)).roundToInt()
        val step = cam.chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f
        evVal?.text = String.format("%+.1f EV", cam.evIndex * step)
    }

    private fun buildPortraitPanel() {
        portraitPanel.removeAllViews()
        val (bar, v) = slider(portraitPanel, "BLUR", 100) { p ->
            prefs.edit().putInt("blur", p).apply()
            blurLabel?.text = fmtBlur(p)
        }
        blurLabel = v
        val p = prefs.getInt("blur", 60)
        bar.progress = p
        v.text = fmtBlur(p)
    }

    private var blurLabel: TextView? = null

    // Show the blur strength the way photographers think about it.
    private fun fmtBlur(p: Int): String {
        val f = 8.0 * (1.4 / 8.0).pow(p / 100.0)
        return String.format("f/%.1f", f)
    }

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        val cur = cam.current ?: return
        if (cur.front) return
        val back = cam.lenses.filter { !it.front }.sortedBy { it.eqFocal }
        for (l in back) {
            val c = chip(l.label + "x")
            c.isSelected = l.id == cur.id && chipZoom == 1f
            styleChip(c)
            c.setOnClickListener {
                if (busy) return@setOnClickListener
                chipZoom = 1f
                if (l.id != cam.current?.id) {
                    wantedLens = l
                    cam.open(l)
                } else {
                    cam.zoom = 1f
                    cam.refresh()
                    buildZoomRow()
                }
            }
            zoomRow.addView(c)
        }
        val range = cam.chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        if (cur.label == "1" && range != null && range.upper >= 2f && back.none { it.label == "2" }) {
            val c = chip("2x")
            c.isSelected = chipZoom == 2f
            styleChip(c)
            c.setOnClickListener {
                if (busy) return@setOnClickListener
                chipZoom = 2f
                cam.zoom = 2f
                cam.refresh()
                buildZoomRow()
            }
            zoomRow.addView(c)
        }
    }

    private fun showTune() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val items = listOf("sharp" to "DETAIL", "nr" to "DENOISE", "color" to "COLOUR", "hdr" to "SHADOWS")
        val bars = ArrayList<Pair<String, SeekBar>>()
        for ((key, label) in items) {
            var tv: TextView? = null
            val (bar, v) = slider(box, label, 100) { p ->
                prefs.edit().putInt(key, p).apply()
                tv?.text = p.toString()
            }
            tv = v
            val p = prefs.getInt(key, 50)
            bar.progress = p
            v.text = p.toString()
            bars.add(key to bar)
        }
        AlertDialog.Builder(this)
            .setTitle("Tune the look")
            .setMessage("50 is the default. These apply to the next photo.")
            .setView(box)
            .setPositiveButton("Done", null)
            .setNeutralButton("Reset") { _, _ ->
                val e = prefs.edit()
                for ((key, _) in bars) e.putInt(key, 50)
                e.apply()
            }
            .show()
    }

    // ------------------------------------------------------------------ misc

    private fun fmtExp(ns: Long): String =
        if (ns >= 400_000_000L) String.format("%.1fs", ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"

    private fun setStatus(msg: String?) {
        if (msg == null) statusView.visibility = View.GONE
        else {
            statusView.text = msg
            statusView.visibility = View.VISIBLE
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun installCrashLog() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val file = File(filesDir, "crash.txt")
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                file.writeText(Log.getStackTraceString(e))
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(t, e)
        }
    }

    private fun showCrashIfAny() {
        val file = File(filesDir, "crash.txt")
        if (!file.exists()) return
        val text = try {
            file.readText()
        } catch (e: Exception) {
            ""
        }
        file.delete()
        if (text.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Netra closed unexpectedly last time")
            .setMessage(text.take(1500))
            .setPositiveButton("Copy report") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Netra crash", text))
                toast("Copied. Paste it to Claude to get it fixed.")
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
