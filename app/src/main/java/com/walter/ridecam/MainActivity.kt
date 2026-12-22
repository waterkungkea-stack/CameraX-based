package com.walter.ridecam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Size
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * RideCam - record rides (moto / bicycle) with the rear camera, the front camera,
 * or both at once (when the phone supports concurrent cameras).
 * Videos are saved to the phone's shared storage: Movies/RideCam/
 */
class MainActivity : AppCompatActivity() {

    private enum class Mode { REAR, FRONT, DUAL }

    private class CamSlot(
        val label: String,
        val facing: Int,
        val cameraId: String,
        val textureView: TextureView,
        val size: Size,
        val sensorOrientation: Int,
    ) {
        @Volatile var closed = false
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var previewSurface: Surface? = null
        var recorder: MediaRecorder? = null
        var pfd: ParcelFileDescriptor? = null
        var uri: Uri? = null
    }

    private lateinit var cm: CameraManager
    private lateinit var prefs: SharedPreferences
    private lateinit var tvPrimary: TextureView
    private lateinit var tvSecondary: TextureView
    private lateinit var txtStatus: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rgQuality: RadioGroup
    private lateinit var rbRear: RadioButton
    private lateinit var rbFront: RadioButton
    private lateinit var rbDual: RadioButton
    private lateinit var cbAudio: CheckBox
    private lateinit var btnRecord: Button

    private lateinit var camThread: HandlerThread
    private lateinit var camHandler: Handler
    private val ui = Handler(Looper.getMainLooper())

    private var slots: List<CamSlot> = emptyList()
    @Volatile private var recording = false
    private var recordStartMs = 0L
    private var askedPermissions = false

    private var rearId: String? = null
    private var frontId: String? = null
    private var dualOk = false

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.RECORD_AUDIO] != true) cbAudio.isChecked = false
            if (res[Manifest.permission.CAMERA] == true) openCurrentMode()
            else setStatus("Camera permission needed - tap Record to ask again")
        }

    private val timerTick = object : Runnable {
        override fun run() {
            if (!recording) return
            val sec = (SystemClock.elapsedRealtime() - recordStartMs) / 1000
            txtStatus.text = "● REC %02d:%02d".format(sec / 60, sec % 60)
            ui.postDelayed(this, 500)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        prefs = getSharedPreferences("ridecam", MODE_PRIVATE)

        tvPrimary = findViewById(R.id.tvPrimary)
        tvSecondary = findViewById(R.id.tvSecondary)
        txtStatus = findViewById(R.id.txtStatus)
        rgMode = findViewById(R.id.rgMode)
        rgQuality = findViewById(R.id.rgQuality)
        rbRear = findViewById(R.id.rbRear)
        rbFront = findViewById(R.id.rbFront)
        rbDual = findViewById(R.id.rbDual)
        cbAudio = findViewById(R.id.cbAudio)
        btnRecord = findViewById(R.id.btnRecord)

        camThread = HandlerThread("RideCamCamera").also { it.start() }
        camHandler = Handler(camThread.looper)

        detectCameras()
        restorePrefs()

        rgMode.setOnCheckedChangeListener { _, _ -> onSettingsChanged() }
        rgQuality.setOnCheckedChangeListener { _, _ -> onSettingsChanged() }
        cbAudio.setOnCheckedChangeListener { _, _ -> savePrefs() }

        btnRecord.setOnClickListener { toggleRecording() }
    }

    override fun onResume() {
        super.onResume()
        startHeadsetControl()
        if (!hasPerm(Manifest.permission.CAMERA)) {
            if (!askedPermissions) {
                askedPermissions = true
                requestPerms()
            } else {
                setStatus("Camera permission needed - tap Record")
            }
        } else {
            openCurrentMode()
        }
    }

    override fun onPause() {
        // Recording stops when the app leaves the screen (no background service in v1).
        stopHeadsetControl()
        ui.removeCallbacks(timerTick)
        val wasRecording = recording
        recording = false
        val cur = slots
        slots = emptyList()
        teardown(cur, wasRecording)
        super.onPause()
    }

    override fun onDestroy() {
        camThread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ record button + headset button

    private var mediaSession: MediaSession? = null
    private var lastToggleMs = 0L

    private fun isHeadsetKey(code: Int) = when (code) {
        KeyEvent.KEYCODE_HEADSETHOOK,        // the centre / "call" / "end call" button of most headsets
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_ENDCALL -> true
        else -> false
    }

    /** Same action as the on-screen Record/Stop button; also used by the headset button. */
    private fun toggleRecording() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggleMs < 1000) return          // ignore double events / button bounce
        if (!hasPerm(Manifest.permission.CAMERA)) {
            requestPerms()
            return
        }
        if (!btnRecord.isEnabled) return               // still starting or stopping
        lastToggleMs = now
        if (recording) {
            stopRecording()
        } else {
            val ready = slots.isNotEmpty() && slots.all { it.device != null && it.previewSurface != null }
            if (ready) beep(true)                      // short tone ends before the recorder starts
            startRecording()
        }
    }

    /** Lets the headset button reach the app even when another app played audio. */
    @Suppress("DEPRECATION")
    private fun startHeadsetControl() {
        if (mediaSession != null) return
        try {
            val ms = MediaSession(this, "RideCamHeadset")
            ms.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ev: KeyEvent? = if (Build.VERSION.SDK_INT >= 33) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    }
                    if (ev != null && isHeadsetKey(ev.keyCode)) {
                        if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) {
                            runOnUiThread { toggleRecording() }
                        }
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            ms.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
                    )
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .build()
            )
            ms.isActive = true
            mediaSession = ms
        } catch (e: Exception) {
            // the on-screen button and onKeyDown below still work
        }
    }

    private fun stopHeadsetControl() {
        quiet { mediaSession?.isActive = false }
        quiet { mediaSession?.release() }
        mediaSession = null
    }

    // Fallback: some phones deliver the headset button as a normal key event to the open screen.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isHeadsetKey(keyCode)) {
            if (event.repeatCount == 0) toggleRecording()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isHeadsetKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    /** Tells the rider the button worked without looking at the screen: vibration, plus a tone. */
    @Suppress("DEPRECATION")
    private fun beep(started: Boolean) {
        quiet {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = if (started) longArrayOf(0, 200) else longArrayOf(0, 120, 100, 120)
            vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
        }
        quiet {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tg.startTone(if (started) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK, 150)
            ui.postDelayed({ quiet { tg.release() } }, 500)
        }
    }

    // ------------------------------------------------------------------ setup / prefs

    private fun detectCameras() {
        rearId = findCameraId(CameraMetadata.LENS_FACING_BACK)
        frontId = findCameraId(CameraMetadata.LENS_FACING_FRONT)
        dualOk = rearId != null && frontId != null && dualSupported(rearId!!, frontId!!)

        if (rearId == null) rbRear.text = "Rear (none)"
        if (frontId == null) rbFront.text = "Front (none)"
        if (!dualOk) rbDual.text = "Dual (not supported)"
        refreshControls(true)
    }

    private fun findCameraId(facing: Int): String? {
        for (id in cm.cameraIdList) {
            val ch = cm.getCameraCharacteristics(id)
            if (ch.get(CameraCharacteristics.LENS_FACING) != facing) continue
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) return id
        }
        return null
    }

    private fun dualSupported(rear: String, front: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            cm.concurrentCameraIds.any { it.contains(rear) && it.contains(front) }
        } catch (e: Exception) {
            false
        }
    }

    private fun restorePrefs() {
        val mode = prefs.getString("mode", "REAR") ?: "REAR"
        val wanted = when (mode) {
            "FRONT" -> if (frontId != null) R.id.rbFront else R.id.rbRear
            "DUAL" -> if (dualOk) R.id.rbDual else R.id.rbRear
            else -> R.id.rbRear
        }
        rgMode.check(if (rearId == null && frontId != null && wanted == R.id.rbRear) R.id.rbFront else wanted)
        rgQuality.check(if (prefs.getInt("quality", 720) == 1080) R.id.rb1080 else R.id.rb720)
        cbAudio.isChecked = prefs.getBoolean("audio", true)
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("mode", currentMode().name)
            .putInt("quality", if (rgQuality.checkedRadioButtonId == R.id.rb1080) 1080 else 720)
            .putBoolean("audio", cbAudio.isChecked)
            .apply()
    }

    private fun onSettingsChanged() {
        if (recording) return
        savePrefs()
        val cur = slots
        slots = emptyList()
        teardown(cur, false)
        // give the camera HAL a moment to release the previous session
        ui.postDelayed({ if (hasPerm(Manifest.permission.CAMERA)) openCurrentMode() }, 400)
    }

    private fun currentMode(): Mode = when (rgMode.checkedRadioButtonId) {
        R.id.rbFront -> Mode.FRONT
        R.id.rbDual -> Mode.DUAL
        else -> Mode.REAR
    }

    private fun refreshControls(enabled: Boolean) {
        for (g in listOf(rgMode, rgQuality)) {
            for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = enabled
        }
        rbRear.isEnabled = enabled && rearId != null
        rbFront.isEnabled = enabled && frontId != null
        rbDual.isEnabled = enabled && dualOk
        cbAudio.isEnabled = enabled
    }

    // ------------------------------------------------------------------ permissions

    private fun hasPerm(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    // ------------------------------------------------------------------ opening cameras

    private fun openCurrentMode() {
        if (slots.isNotEmpty() || recording) return
        val mode = currentMode()
        val built = buildSlots(mode)
        if (built == null) {
            setStatus("No usable camera for this mode")
            return
        }
        slots = built
        tvSecondary.visibility = if (mode == Mode.DUAL) View.VISIBLE else View.GONE
        for (s in built) openSlot(s)
        setStatus("Ready - headset button also records")
    }

    private fun buildSlots(mode: Mode): List<CamSlot>? {
        val q = if (rgQuality.checkedRadioButtonId == R.id.rb1080) 1080 else 720
        val h = if (mode == Mode.DUAL) 720 else q

        fun make(label: String, facing: Int, id: String?, tv: TextureView): CamSlot? {
            if (id == null) {
                toast("No $label camera found")
                return null
            }
            val ch = cm.getCameraCharacteristics(id)
            val so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            return CamSlot(label, facing, id, tv, pickSize(id, h), so)
        }

        return when (mode) {
            Mode.REAR -> make("rear", CameraMetadata.LENS_FACING_BACK, rearId, tvPrimary)?.let { listOf(it) }
            Mode.FRONT -> make("front", CameraMetadata.LENS_FACING_FRONT, frontId, tvPrimary)?.let { listOf(it) }
            Mode.DUAL -> {
                val a = make("rear", CameraMetadata.LENS_FACING_BACK, rearId, tvPrimary)
                val b = make("front", CameraMetadata.LENS_FACING_FRONT, frontId, tvSecondary)
                if (a != null && b != null) listOf(a, b) else null
            }
        }
    }

    private fun pickSize(id: String, targetHeight: Int): Size {
        val map = cm.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaRecorder::class.java) ?: arrayOf(Size(1280, 720))
        val wide = sizes.filter { it.width * 9 == it.height * 16 && it.height <= targetHeight }
        return wide.maxByOrNull { it.height }
            ?: sizes.filter { it.height <= targetHeight }.maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    @SuppressLint("MissingPermission")
    private fun openSlot(slot: CamSlot) {
        val begin = {
            val st = slot.textureView.surfaceTexture
            if (st != null && !slot.closed) {
                st.setDefaultBufferSize(slot.size.width, slot.size.height)
                applyTransform(slot.textureView, slot.size)
                try {
                    cm.openCamera(slot.cameraId, object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (slot.closed) {
                                camera.close()
                                return
                            }
                            slot.device = camera
                            startPreview(slot)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            slot.device = null
                            if (recording) runOnUiThread { stopRecording() }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            slot.device = null
                            toast("Camera ${slot.label} error ($error)")
                            if (recording) runOnUiThread { stopRecording() }
                        }
                    }, camHandler)
                } catch (e: Exception) {
                    toast("Cannot open ${slot.label} camera: ${e.message}")
                }
            }
        }

        // always (re)attach the listener so resizes use the current slot's size
        slot.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = begin()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                applyTransform(slot.textureView, slot.size)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (slot.textureView.isAvailable) begin()
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

    private fun applyTransform(tv: TextureView, size: Size) {
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val rotation = displayRotation()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, vw, vh)
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, size.height.toFloat(), size.width.toFloat())
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(vh / size.height, vw / size.width)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else {
            // Portrait: the preview arrives upright as (height x width). Keep its aspect
            // ratio and crop to fill the view instead of stretching it.
            val bw = size.height.toFloat()
            val bh = size.width.toFloat()
            val s = max(vw / bw, vh / bh)
            matrix.postScale(s * bw / vw, s * bh / vh, cx, cy)
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180f, cx, cy)
        }
        runOnUiThread { tv.setTransform(matrix) }
    }

    // ------------------------------------------------------------------ preview / sessions

    private fun startPreview(slot: CamSlot) {
        val dev = slot.device ?: return
        val st = slot.textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(slot.size.width, slot.size.height)
        val surface = slot.previewSurface ?: Surface(st).also { slot.previewSurface = it }
        try {
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }.build()
            createSession(slot, listOf(surface), req, null)
        } catch (e: Exception) {
            toast("Preview failed: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        slot: CamSlot,
        surfaces: List<Surface>,
        request: CaptureRequest,
        done: ((Boolean) -> Unit)?,
    ) {
        val dev = slot.device
        if (dev == null) {
            done?.invoke(false)
            return
        }
        try {
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (slot.closed) {
                        s.close()
                        done?.invoke(false)
                        return
                    }
                    slot.session = s
                    try {
                        s.setRepeatingRequest(request, null, camHandler)
                        done?.invoke(true)
                    } catch (e: Exception) {
                        done?.invoke(false)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    toast("Camera ${slot.label}: session configuration failed")
                    done?.invoke(false)
                }
            }, camHandler)
        } catch (e: Exception) {
            toast("Session error: ${e.message}")
            done?.invoke(false)
        }
    }

    // ------------------------------------------------------------------ recording

    private fun startRecording() {
        val cur = slots
        if (recording || cur.isEmpty() || cur.any { it.device == null || it.previewSurface == null }) {
            toast("Camera not ready yet")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val audio = cbAudio.isChecked && hasPerm(Manifest.permission.RECORD_AUDIO)
        btnRecord.isEnabled = false
        refreshControls(false)

        camHandler.post {
            try {
                // only the first recorder captures audio (the mic can't be shared)
                cur.forEachIndexed { i, s -> prepareRecorder(s, stamp, audio && i == 0) }
            } catch (e: Exception) {
                cur.forEach { discardRecorder(it) }
                toast("Cannot start recording: ${e.message}")
                runOnUiThread { btnRecord.isEnabled = true; refreshControls(true) }
                return@post
            }

            val remaining = AtomicInteger(cur.size)
            val failed = AtomicBoolean(false)
            for (s in cur) {
                try {
                    val dev = s.device!!
                    val recSurface = s.recorder!!.surface
                    val preview = s.previewSurface!!
                    val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(preview)
                        addTarget(recSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }.build()
                    createSession(s, listOf(preview, recSurface), req) { ok ->
                        if (!ok) failed.set(true)
                        if (remaining.decrementAndGet() == 0) onSessionsReady(cur, failed.get())
                    }
                } catch (e: Exception) {
                    failed.set(true)
                    if (remaining.decrementAndGet() == 0) onSessionsReady(cur, true)
                }
            }
        }
    }

    private fun onSessionsReady(cur: List<CamSlot>, failed: Boolean) {
        var ok = !failed
        if (ok) {
            try {
                cur.forEach { it.recorder!!.start() }
            } catch (e: Exception) {
                toast("Recorder start failed: ${e.message}")
                ok = false
            }
        }
        if (!ok) {
            cur.forEach { discardRecorder(it) }
            cur.forEach { startPreview(it) }
            runOnUiThread { btnRecord.isEnabled = true; refreshControls(true); setStatus("Ready") }
            return
        }
        recording = true
        recordStartMs = SystemClock.elapsedRealtime()
        runOnUiThread {
            btnRecord.text = "Stop"
            btnRecord.isEnabled = true
            ui.post(timerTick)
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        val cur = slots
        btnRecord.isEnabled = false
        ui.removeCallbacks(timerTick)
        camHandler.post {
            for (s in cur) {
                quiet { s.session?.stopRepeating() }
                quiet { s.session?.abortCaptures() }
                quiet { s.session?.close() }
                s.session = null
            }
            quiet { Thread.sleep(150) }
            for (s in cur) finishRecorder(s)
            for (s in cur) startPreview(s)
            runOnUiThread {
                btnRecord.text = "Record"
                btnRecord.isEnabled = true
                refreshControls(true)
                setStatus("Saved to Movies/RideCam")
                beep(false)
            }
        }
    }

    private fun orientationHint(s: CamSlot): Int {
        val deg = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (s.facing == CameraMetadata.LENS_FACING_FRONT) {
            (s.sensorOrientation + deg) % 360
        } else {
            (s.sensorOrientation - deg + 360) % 360
        }
    }

    @Suppress("DEPRECATION")
    private fun prepareRecorder(s: CamSlot, stamp: String, audio: Boolean) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "RideCam_${stamp}_${s.label}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/RideCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create file in Movies/RideCam")
        s.uri = uri
        val pfd = contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IOException("Could not open output file")
        s.pfd = pfd

        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
        s.recorder = r
        if (audio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(pfd.fileDescriptor)
        val bitrate = when {
            slots.size > 1 -> 5_000_000
            s.size.height >= 1080 -> 12_000_000
            else -> 6_000_000
        }
        r.setVideoEncodingBitRate(bitrate)
        r.setVideoFrameRate(30)
        r.setVideoSize(s.size.width, s.size.height)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
        }
        r.setOrientationHint(orientationHint(s))
        r.prepare()
    }

    private fun finishRecorder(s: CamSlot) {
        val r = s.recorder
        var ok = true
        try {
            r?.stop()
        } catch (e: RuntimeException) {
            ok = false // stopped too quickly - no valid data
        }
        quiet { r?.reset() }
        quiet { r?.release() }
        s.recorder = null
        quiet { s.pfd?.close() }
        s.pfd = null
        val uri = s.uri
        s.uri = null
        if (uri != null) {
            quiet {
                if (ok) {
                    val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, v, null, null)
                } else {
                    contentResolver.delete(uri, null, null)
                }
            }
        }
    }

    private fun discardRecorder(s: CamSlot) {
        quiet { s.recorder?.release() }
        s.recorder = null
        quiet { s.pfd?.close() }
        s.pfd = null
        val uri = s.uri
        s.uri = null
        if (uri != null) quiet { contentResolver.delete(uri, null, null) }
    }

    /** Closes cameras on the camera thread. If a recording was running it is finalised first. */
    private fun teardown(cur: List<CamSlot>, wasRecording: Boolean) {
        cur.forEach { it.closed = true }
        camHandler.post {
            for (s in cur) {
                quiet { s.session?.stopRepeating() }
                quiet { s.session?.close() }
                s.session = null
                if (s.recorder != null) {
                    if (wasRecording) {
                        quiet { Thread.sleep(150) }
                        finishRecorder(s)
                    } else {
                        discardRecorder(s)
                    }
                }
                quiet { s.device?.close() }
                s.device = null
                quiet { s.previewSurface?.release() }
                s.previewSurface = null
            }
            runOnUiThread {
                if (!isFinishing) {
                    btnRecord.text = "Record"
                    btnRecord.isEnabled = true
                    refreshControls(true)
                }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private inline fun quiet(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // ignored on purpose
        }
    }

    private fun setStatus(msg: String) = runOnUiThread { txtStatus.text = msg }

    private fun toast(msg: String) =
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
}
