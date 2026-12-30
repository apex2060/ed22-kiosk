package org.ed22.kiosk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * House-tablet remote still photo. One JPEG from the requested camera, after a mandatory full-screen
 * notice, uploaded with the command's signed PUT URL. The camera is always released. Nothing is
 * written to the gallery, and the signed URL is never logged.
 */
object CameraPhoto {
    private const val TAG = "CameraPhoto"
    private const val PREFS = "kiosk_camera_photo"
    private const val KEY_RATE = "rate"
    private const val AE_SETTLE_MS = 800L
    private const val NOTICE_WAIT_MS = 4_000L
    private const val CAPTURE_WAIT_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    @Volatile var inProgress = false
        private set
    @Volatile private var finalWritten = false
    private var overlay: View? = null
    private var noticeText: TextView? = null
    private var countText: TextView? = null
    private var wake: PowerManager.WakeLock? = null
    private var cameraThread: HandlerThread? = null
    private var app: Context? = null
    private var active: CameraPhotoPlan.Command? = null
    private var explorerStudentId: String? = null

    fun cameraGranted(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun setExplorerStudentId(id: String?) {
        explorerStudentId = id?.takeIf { it.isNotBlank() }
        if (inProgress) maybeCancel()
    }

    fun onVisitOrChildChanged() {
        if (inProgress) maybeCancel()
    }

    /** House explorer top-level `cameraPhoto`. Family devices never call this. */
    fun onCommand(ctx: Context, cmd: JSONObject) {
        val c = ctx.applicationContext
        app = c
        val parsed = CameraPhotoPlan.parse(cmd)
        val id = RemoteCommands.id(cmd) ?: return
        val camera = CameraPhotoPlan.cameraFacing(cmd.optString("camera")) ?: cmd.optString("camera")
        val now = System.currentTimeMillis()
        if (parsed == null || CameraPhotoPlan.cameraFacing(parsed.camera) == null) {
            val exp = (cmd.opt("putExpiresAt") as? Number)?.toLong()
            val why = if (CameraPhotoPlan.stale(id, exp, now)) CameraPhotoPlan.WHY_STALE else CameraPhotoPlan.WHY_CAMERA
            report(id, camera.ifBlank { "front" }, false, why, CameraPhotoPlan.PHASE_DONE)
            return
        }
        if (CameraPhotoPlan.stale(parsed.id, parsed.putExpiresAt, now)) {
            report(parsed.id, parsed.camera, false, CameraPhotoPlan.WHY_STALE, CameraPhotoPlan.PHASE_DONE)
            return
        }
        val put = CameraPhotoPlan.putUrl(parsed.put, HolDevice.serviceId(c))
        if (put == null) {
            report(parsed.id, parsed.camera, false, CameraPhotoPlan.WHY_URL, CameraPhotoPlan.PHASE_DONE)
            return
        }
        val why = CameraPhotoPlan.refuseStart(
            visiting = HolVisit.visiting(c) || HolLogin.inFlight,
            child = childNow(c),
            busy = CameraPhotoPlan.busy(inProgress, PlaySetup.isOpen(c), Prefs.isMaintenance(c)),
            rateOk = CameraPhotoPlan.rateOk(rateTimes(c), now),
            permission = cameraGranted(c),
            hasCamera = hasCamera(c, parsed.camera),
        )
        if (why != null) {
            report(parsed.id, parsed.camera, false, why, CameraPhotoPlan.PHASE_DONE)
            return
        }
        start(c, parsed.copy(put = put))
    }

    fun attach() {
        if (inProgress && overlay == null) showOverlay()
    }

    private fun start(ctx: Context, cmd: CameraPhotoPlan.Command) {
        inProgress = true
        cancelled.set(false)
        finalWritten = false
        active = cmd
        rememberRate(ctx, System.currentTimeMillis())
        wakeScreen(ctx)
        if (!MainActivity.inForeground) DeviceSync.openKiosk(ctx)
        showOverlay()
        report(cmd.id, cmd.camera, true, "", CameraPhotoPlan.PHASE_NOTICE)
        waitForNotice(cmd, 0)
    }

    private fun waitForNotice(cmd: CameraPhotoPlan.Command, waited: Long) {
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        maybeCancel()
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        if (noticeVisible()) {
            countdown(cmd, 3)
            return
        }
        if (waited >= NOTICE_WAIT_MS) {
            hideNotice()
            releaseCamera()
            report(cmd.id, cmd.camera, false, CameraPhotoPlan.WHY_NOTICE, CameraPhotoPlan.PHASE_DONE)
            clearActive()
            return
        }
        if (!MainActivity.inForeground) app?.let { DeviceSync.openKiosk(it) }
        showOverlay()
        main.postDelayed({ waitForNotice(cmd, waited + 200) }, 200)
    }

    private fun countdown(cmd: CameraPhotoPlan.Command, n: Int) {
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        maybeCancel()
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        countText?.text = n.toString()
        if (n <= 1) {
            main.postDelayed({ captureAfterNotice(cmd) }, 1_000)
        } else {
            main.postDelayed({ countdown(cmd, n - 1) }, 1_000)
        }
    }

    private fun captureAfterNotice(cmd: CameraPhotoPlan.Command) {
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        maybeCancel()
        if (cancelled.get()) {
            finishCancel(cmd)
            return
        }
        if (!noticeVisible()) {
            hideNotice()
            report(cmd.id, cmd.camera, false, CameraPhotoPlan.WHY_NOTICE, CameraPhotoPlan.PHASE_DONE)
            clearActive()
            return
        }
        Thread({
            val jpeg = runCatching { captureJpeg(cmd.camera) }
            main.post {
                hideNotice()
                releaseWake()
                if (cancelled.get()) {
                    jpeg.getOrNull()?.fill(0)
                    finishCancel(cmd)
                    return@post
                }
                val bytes = jpeg.getOrNull()
                if (bytes == null || !CameraPhotoPlan.jpegOk(bytes.size)) {
                    val why = jpeg.exceptionOrNull()?.message?.takeIf { it in FAIL_WHYS }
                        ?: CameraPhotoPlan.WHY_NO_CAMERA
                    report(cmd.id, cmd.camera, false, why, CameraPhotoPlan.PHASE_DONE)
                    clearActive()
                    return@post
                }
                report(cmd.id, cmd.camera, true, "", CameraPhotoPlan.PHASE_UPLOADING)
                Thread({
                    val uploaded = upload(cmd.put, bytes)
                    bytes.fill(0)
                    main.post {
                        if (cancelled.get()) {
                            finishCancel(cmd)
                            return@post
                        }
                        maybeCancel()
                        if (cancelled.get()) {
                            finishCancel(cmd)
                            return@post
                        }
                        if (uploaded) report(cmd.id, cmd.camera, true, "", CameraPhotoPlan.PHASE_DONE)
                        else report(cmd.id, cmd.camera, false, CameraPhotoPlan.WHY_UPLOAD, CameraPhotoPlan.PHASE_DONE)
                        clearActive()
                    }
                }, "kiosk-camera-upload").start()
            }
        }, "kiosk-camera-capture").start()
    }

    private val FAIL_WHYS = setOf(
        CameraPhotoPlan.WHY_NO_CAMERA, CameraPhotoPlan.WHY_BUSY, CameraPhotoPlan.WHY_PERMISSION,
        CameraPhotoPlan.WHY_CANCELLED,
    )

    private fun captureJpeg(camera: String): ByteArray {
        val ctx = app ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        if (!cameraGranted(ctx)) throw IllegalStateException(CameraPhotoPlan.WHY_PERMISSION)
        val mgr = ctx.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        val id = cameraId(mgr, camera) ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        val chars = mgr.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        val sizes = map.getOutputSizes(ImageFormat.JPEG) ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        val size = sizes.minBy { kotlin.math.abs(maxOf(it.width, it.height) - CameraPhotoPlan.MAX_SIDE_PX) }
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        val thread = HandlerThread("kiosk-camera").also { it.start() }
        cameraThread = thread
        val camHandler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(640, 480) }
        val preview = Surface(texture)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val opened = CountDownLatch(1)
        val captured = CountDownLatch(1)
        var jpeg: ByteArray? = null
        var openError: String? = null
        try {
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val data = ByteArray(buf.remaining())
                    buf.get(data)
                    jpeg = data
                } finally {
                    img.close()
                    captured.countDown()
                }
            }, camHandler)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    opened.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    openError = CameraPhotoPlan.WHY_BUSY
                    camera.close()
                    opened.countDown()
                    captured.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    openError = if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                        error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
                    ) CameraPhotoPlan.WHY_BUSY else CameraPhotoPlan.WHY_NO_CAMERA
                    camera.close()
                    opened.countDown()
                    captured.countDown()
                }
            }, camHandler)
            if (!opened.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS) || device == null) {
                throw IllegalStateException(openError ?: CameraPhotoPlan.WHY_NO_CAMERA)
            }
            openError?.let { throw IllegalStateException(it) }
            val cam = device!!
            val sessionLatch = CountDownLatch(1)
            cam.createCaptureSession(listOf(preview, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    sessionLatch.countDown()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    sessionLatch.countDown()
                }
            }, camHandler)
            if (!sessionLatch.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS) || session == null) {
                throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
            }
            val previewReq = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session!!.setRepeatingRequest(previewReq.build(), null, camHandler)
            Thread.sleep(AE_SETTLE_MS)
            if (cancelled.get()) throw IllegalStateException(CameraPhotoPlan.WHY_CANCELLED)
            val still = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                // Pixels stay in sensor orientation; [uprightJpeg] rotates them. EXIF is dropped on recompress.
                set(CaptureRequest.JPEG_ORIENTATION, 0)
                set(CaptureRequest.JPEG_QUALITY, CameraPhotoPlan.JPEG_QUALITY.toByte())
            }
            session!!.capture(still.build(), null, camHandler)
            if (!captured.await(CAPTURE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
            }
            val raw = jpeg ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
            return uprightJpeg(raw, sensor, facing)
        } catch (e: SecurityException) {
            throw IllegalStateException(CameraPhotoPlan.WHY_PERMISSION)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader.close() }
            runCatching { preview.release() }
            runCatching { texture.release() }
            thread.quitSafely()
            cameraThread = null
        }
    }

    private fun jpegOrientation(sensor: Int, facing: Int?): Int {
        val rotation = MainActivity.current?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val degrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) (sensor + degrees) % 360
        else (sensor - degrees + 360) % 360
    }

    /** Decode, rotate upright, scale, recompress. Recompressing drops location EXIF. */
    private fun uprightJpeg(raw: ByteArray, sensor: Int, facing: Int?): ByteArray {
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size)
            ?: throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        val degrees = jpegOrientation(sensor, facing)
        val rotated = if (degrees == 0) decoded else {
            val m = Matrix().apply { postRotate(degrees.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                if (it != decoded) decoded.recycle()
            }
        }
        val (w, h) = CameraPhotoPlan.scale(rotated.width, rotated.height)
        val scaled = if (w == rotated.width && h == rotated.height) rotated
        else Bitmap.createScaledBitmap(rotated, w, h, true).also {
            if (it != rotated) rotated.recycle()
        }
        var quality = CameraPhotoPlan.JPEG_QUALITY
        var out: ByteArray
        do {
            val buf = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, buf)
            out = buf.toByteArray()
            quality -= 10
        } while (out.size > CameraPhotoPlan.MAX_BYTES && quality >= 40)
        scaled.recycle()
        if (!CameraPhotoPlan.jpegOk(out.size)) throw IllegalStateException(CameraPhotoPlan.WHY_NO_CAMERA)
        return out
    }

    /** HTTP PUT, Content-Type image/jpeg, no redirects. Only 200 is success. Never logs the URL. */
    private fun upload(put: String, bytes: ByteArray): Boolean {
        val conn = (URL(put).openConnection() as HttpURLConnection)
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.useCaches = false
            conn.doOutput = true
            conn.requestMethod = "PUT"
            conn.setRequestProperty("Content-Type", "image/jpeg")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code in 300..399) {
                Log.w(TAG, "upload refused redirect")
                false
            } else code == 200
        } catch (e: Exception) {
            Log.w(TAG, "upload failed: ${e.javaClass.simpleName}")
            false
        } finally {
            conn.disconnect()
        }
    }

    private fun hasCamera(ctx: Context, camera: String): Boolean =
        cameraId(ctx.getSystemService(CameraManager::class.java), camera) != null

    private fun cameraId(mgr: CameraManager?, camera: String): String? {
        if (mgr == null) return null
        val want = if (camera == "back") CameraCharacteristics.LENS_FACING_BACK
        else CameraCharacteristics.LENS_FACING_FRONT
        return mgr.cameraIdList.firstOrNull { id ->
            mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == want
        }
    }

    private fun childNow(ctx: Context): Boolean = CameraPhotoPlan.childSignedIn(
        HolVisit.explorerState(ctx).studentId,
        Prefs.activeStudentId(ctx),
        explorerStudentId ?: Prefs.docStudentId(ctx),
    )

    private fun maybeCancel() {
        val ctx = app ?: return
        if (!inProgress) return
        if (CameraPhotoPlan.cancelWhy(HolVisit.visiting(ctx) || HolLogin.inFlight, childNow(ctx)) != null) cancelled.set(true)
        if (PlaySetup.isOpen(ctx) || Prefs.isMaintenance(ctx)) cancelled.set(true)
    }

    private fun finishCancel(cmd: CameraPhotoPlan.Command) {
        hideNotice()
        releaseCamera()
        releaseWake()
        report(cmd.id, cmd.camera, false, CameraPhotoPlan.WHY_CANCELLED, CameraPhotoPlan.PHASE_DONE)
        clearActive()
    }

    private fun noticeVisible(): Boolean {
        val v = overlay ?: return false
        val a = MainActivity.current ?: return false
        if (!MainActivity.inForeground || a.isDestroyed) return false
        if (!v.isShown || v.width <= 0 || v.height <= 0) return false
        val pm = a.getSystemService(PowerManager::class.java)
        return pm?.isInteractive == true
    }

    private fun showOverlay() {
        val a = MainActivity.current ?: return
        val cmd = active ?: return
        if (overlay != null && overlay?.parent != null) {
            overlay?.bringToFront()
            return
        }
        runCatching {
            val box = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#1F2A44"))
                isClickable = true
            }
            val title = TextView(a).apply {
                text = CameraPhotoPlan.noticeText(cmd.camera)
                setTextColor(Color.WHITE)
                textSize = 28f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 24)
            }
            val count = TextView(a).apply {
                text = "3"
                setTextColor(Color.WHITE)
                textSize = 72f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            box.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(count, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            a.addContentView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            overlay = box
            noticeText = title
            countText = count
        }
    }

    private fun hideNotice() {
        runCatching { overlay?.let { (it.parent as? ViewGroup)?.removeView(it) } }
        overlay = null
        noticeText = null
        countText = null
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(c: Context) {
        try {
            val pm = c.getSystemService(PowerManager::class.java)
            wake = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "ed22kiosk:cameraPhoto"
            ).apply { acquire(20_000) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "wake lock failed", e)
        }
        MainActivity.current?.let { a ->
            runCatching { a.setShowWhenLocked(true); a.setTurnScreenOn(true) }
        }
        if (!MainActivity.inForeground) DeviceSync.openKiosk(c)
    }

    private fun releaseWake() {
        runCatching { if (wake?.isHeld == true) wake?.release() }
        wake = null
    }

    private fun releaseCamera() {
        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
    }

    private fun clearActive() {
        inProgress = false
        active = null
        cancelled.set(false)
    }

    private fun report(id: String, camera: String, ok: Boolean, why: String, phase: String) {
        if (!CameraPhotoPlan.keepFinal(finalWritten, phase)) return
        if (phase == CameraPhotoPlan.PHASE_DONE) finalWritten = true
        val payload = if (ok && phase == CameraPhotoPlan.PHASE_DONE) CameraPhotoPlan.done(id, camera, System.currentTimeMillis())
        else if (!ok) CameraPhotoPlan.fail(id, camera, why, System.currentTimeMillis())
        else CameraPhotoPlan.progress(id, camera, phase, System.currentTimeMillis())
        DeviceSync.reportCameraRemote(payload)
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun rateTimes(ctx: Context): List<Long> =
        prefs(ctx).getString(KEY_RATE, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    private fun rememberRate(ctx: Context, now: Long) {
        val next = CameraPhotoPlan.trimRate(rateTimes(ctx), now) + now
        prefs(ctx).edit().putString(KEY_RATE, next.joinToString(",")).commit()
    }
}
