package com.drazad.hackcctv

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class CamService : Service() {

    companion object {
        @Volatile var running = false
        @Volatile var lastJpeg: ByteArray? = null
        val clients = AtomicInteger(0)

        fun ip(): String {
            var fallback = "0.0.0.0"
            try {
                val en = NetworkInterface.getNetworkInterfaces() ?: return fallback
                for (ni in en) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && !a.isLoopbackAddress) {
                            val ad = a.hostAddress ?: continue
                            val n = ni.name
                            if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) return ad
                            fallback = ad
                        }
                    }
                }
            } catch (e: Exception) {
            }
            return fallback
        }
    }

    private var token = ""
    private var port = 8080
    private var back = true
    private var rotExtra = 0
    private var maxW = 960
    private var quality = 65
    private var rot = 0
    private var lastT = 0L

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cam: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var server: ServerSocket? = null
    private var wl: PowerManager.WakeLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        startFg()
        if (running) return START_NOT_STICKY
        token = i?.getStringExtra("key") ?: ""
        if (token.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        port = i?.getIntExtra("port", 8080) ?: 8080
        back = i?.getBooleanExtra("back", true) ?: true
        rotExtra = i?.getIntExtra("rot", 0) ?: 0
        val q = (i?.getIntExtra("q", 1) ?: 1).coerceIn(0, 2)
        maxW = intArrayOf(640, 960, 1280)[q]
        quality = intArrayOf(55, 65, 75)[q]

        running = true
        lastJpeg = null
        wl = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cctv:cam").apply { acquire() }
        thread = HandlerThread("cam").also { it.start() }
        handler = Handler(thread!!.looper)
        openCam()
        startServer()
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("cctv", "CCTV", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "cctv")
            .setContentTitle("DRAZAD//CCTV aktif")
            .setContentText("kamera HP ini sedang disiarkan")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else startForeground(1, n)
    }

    override fun onDestroy() {
        running = false
        try { server?.close() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        try { cam?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { thread?.quitSafely() } catch (e: Exception) {}
        try { if (wl?.isHeld == true) wl?.release() } catch (e: Exception) {}
        lastJpeg = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ camera

    @SuppressLint("MissingPermission")
    private fun openCam() {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val want = if (back) CameraCharacteristics.LENS_FACING_BACK
            else CameraCharacteristics.LENS_FACING_FRONT
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want
            } ?: cm.cameraIdList[0]
            val ch = cm.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)
            val size = sizes.filter { it.width <= maxW }.maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height }!!
            rot = ((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) + rotExtra) % 360

            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader = r
            r.setOnImageAvailableListener({ rd ->
                try {
                    val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastT >= 100) {
                            lastT = now
                            lastJpeg = toJpeg(img)
                        }
                    } finally {
                        img.close()
                    }
                } catch (e: Exception) {
                }
            }, handler)

            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    cam = c
                    try {
                        val req = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(r.surface)
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )
                        }
                        @Suppress("DEPRECATION")
                        c.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try { s.setRepeatingRequest(req.build(), null, handler) } catch (e: Exception) {}
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        }, handler)
                    } catch (e: Exception) {
                    }
                }

                override fun onDisconnected(c: CameraDevice) { c.close() }
                override fun onError(c: CameraDevice, e: Int) { c.close() }
            }, handler)
        } catch (e: Exception) {
        }
    }

    private fun toJpeg(img: Image): ByteArray {
        val w = img.width
        val h = img.height
        val nv = ByteArray(w * h * 3 / 2)
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        var pos = 0
        val yb = yp.buffer
        for (row in 0 until h) {
            yb.position(row * yp.rowStride)
            yb.get(nv, pos, w)
            pos += w
        }
        val ub = up.buffer
        val vb = vp.buffer
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                nv[pos++] = vb.get(row * vp.rowStride + col * vp.pixelStride)
                nv[pos++] = ub.get(row * up.rowStride + col * up.pixelStride)
            }
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        var jpg = out.toByteArray()
        if (rot != 0) {
            val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            val m = Matrix().apply { postRotate(rot.toFloat()) }
            val rb = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            val o2 = ByteArrayOutputStream()
            rb.compress(Bitmap.CompressFormat.JPEG, quality, o2)
            bmp.recycle()
            rb.recycle()
            jpg = o2.toByteArray()
        }
        return jpg
    }

    // ------------------------------------------------------------ http server

    private fun startServer() {
        Thread {
            try {
                val ss = ServerSocket(port)
                server = ss
                while (!ss.isClosed) {
                    val s = ss.accept()
                    Thread { handle(s) }.start()
                }
            } catch (e: Exception) {
            }
        }.start()
    }

    private fun reply(out: OutputStream, code: String, type: String, body: ByteArray) {
        out.write(
            ("HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun handle(s: Socket) {
        var counted = false
        try {
            s.soTimeout = 5000
            val br = BufferedReader(InputStreamReader(s.getInputStream()))
            val line = br.readLine() ?: return
            while (true) {
                val l = br.readLine()
                if (l == null || l.isEmpty()) break
            }
            s.soTimeout = 0
            val path = line.split(" ").getOrNull(1) ?: "/"
            val out = BufferedOutputStream(s.getOutputStream())
            val key = Regex("key=([^&\\s]+)").find(path)?.groupValues?.get(1) ?: ""
            if (!MessageDigest.isEqual(key.toByteArray(), token.toByteArray())) {
                reply(out, "401 Unauthorized", "text/plain", "akses ditolak".toByteArray())
                return
            }
            when {
                path.startsWith("/snapshot") -> {
                    val j = lastJpeg
                    if (j == null) reply(out, "503 Service Unavailable", "text/plain", "kamera belum siap".toByteArray())
                    else reply(out, "200 OK", "image/jpeg", j)
                }
                path.startsWith("/stream") -> {
                    clients.incrementAndGet()
                    counted = true
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.flush()
                    var last: ByteArray? = null
                    while (running && !s.isClosed) {
                        val j = lastJpeg
                        if (j != null && j !== last) {
                            last = j
                            out.write(
                                ("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${j.size}\r\n\r\n").toByteArray()
                            )
                            out.write(j)
                            out.write("\r\n".toByteArray())
                            out.flush()
                        } else Thread.sleep(40)
                    }
                }
                else -> {
                    val html = "<html><head><meta name=viewport content='width=device-width'></head>" +
                            "<body style='margin:0;background:#000'><img src='/stream?key=$token' " +
                            "style='width:100%'></body></html>"
                    reply(out, "200 OK", "text/html", html.toByteArray())
                }
            }
        } catch (e: Exception) {
        } finally {
            if (counted) clients.decrementAndGet()
            try { s.close() } catch (e: Exception) {}
        }
    }
}
