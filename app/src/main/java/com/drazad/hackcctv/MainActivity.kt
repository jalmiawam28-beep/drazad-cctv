package com.drazad.hackcctv

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private val h = Handler(Looper.getMainLooper())
    private var themeI = 0
    private var mode = 0 // 0 kamera, 1 pantau

    private val themes = intArrayOf(
        0xFF00FF66.toInt(), 0xFFFFB000.toInt(), 0xFF00E5FF.toInt(),
        0xFFFF3B3B.toInt(), 0xFFFF00FF.toInt()
    )
    private val fg: Int get() = themes[themeI]

    private var camInfo: TextView? = null
    private var statusTv: TextView? = null
    private var urlEt: EditText? = null
    private var img: ImageView? = null
    private var sv: SurfaceView? = null
    private var player: ExoPlayer? = null
    private var viewGen = 0

    private val tick = object : Runnable {
        override fun run() {
            updateCam()
            h.postDelayed(this, 1000)
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        prefs = getSharedPreferences("hc", MODE_PRIVATE)
        themeI = prefs.getInt("theme", 0).coerceIn(0, themes.size - 1)
        buildUi()
        h.post(tick)
    }

    override fun onPause() {
        stopView()
        super.onPause()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        stopView()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchService()
        } else toast("izin kamera ditolak")
    }

    // ------------------------------------------------------------ helpers

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun mono(t: String, size: Float = 13f, c: Int = fg) = TextView(this).apply {
        text = t
        textSize = size
        typeface = Typeface.MONOSPACE
        setTextColor(c)
    }

    private fun btn(t: String, a: () -> Unit) = mono(t, 12f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(2), dp(12), dp(2), dp(12))
        setOnClickListener { a() }
    }

    private fun line() = View(this).apply { setBackgroundColor(alpha(fg, 0x66)) }

    private fun lp() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun key(): String = prefs.getString("key", null) ?: newKey()

    private fun newKey(): String {
        val a = "abcdefghjkmnpqrstuvwxyz23456789"
        val r = SecureRandom()
        val k = (1..8).map { a[r.nextInt(a.length)] }.joinToString("")
        prefs.edit().putString("key", k).apply()
        return k
    }

    private fun pick(title: String, items: List<String>, ok: (Int) -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setItems(items.toTypedArray()) { _, w -> ok(w) }.show()
    }

    // ------------------------------------------------------------ UI

    private fun buildUi() {
        stopView()
        camInfo = null; statusTv = null; urlEt = null; img = null; sv = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        root.addView(mono("root@drazad:~# ./cctv --serve --watch", 12f))
        root.addView(line(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(6) })

        val tabs = LinearLayout(this)
        tabs.addView(btn(if (mode == 0) "[KAMERA]" else "[kamera]") { mode = 0; buildUi() }, lp())
        tabs.addView(btn(if (mode == 1) "[PANTAU]" else "[pantau]") { mode = 1; buildUi() }, lp())
        tabs.addView(btn("[mod]") { modMenu() }, lp())
        root.addView(tabs)

        if (mode == 0) buildCamPanel(root) else buildViewPanel(root)
        setContentView(root)
        updateCam()
    }

    private fun buildCamPanel(root: LinearLayout) {
        camInfo = mono("", 13f).apply { setPadding(0, dp(12), 0, dp(12)) }
        root.addView(camInfo)

        val row = LinearLayout(this)
        row.addView(btn("[mulai]") { startCam() }, lp())
        row.addView(btn("[stop]") { stopCam() }, lp())
        row.addView(btn(if (prefs.getBoolean("back", true)) "[kamera:belakang]" else "[kamera:depan]") {
            prefs.edit().putBoolean("back", !prefs.getBoolean("back", true)).apply()
            restartIfRunning()
            buildUi()
        }, lp())
        root.addView(row)

        root.addView(line(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(10) })
        root.addView(
            mono(
                "# cara nonton dari HP lain (satu wifi):\n" +
                        "  1. buka link di atas lewat browser, atau\n" +
                        "  2. tab [pantau] di aplikasi ini, tempel link /stream\n\n" +
                        "# notifikasi selalu tampil saat kamera aktif.\n" +
                        "# pakai hanya untuk area milikmu sendiri.\n" +
                        "# jangan bagikan link + key ke orang asing.",
                11f, alpha(fg, 0xAA)
            ).apply { setPadding(0, dp(10), 0, 0) }
        )
    }

    private fun buildViewPanel(root: LinearLayout) {
        val et = EditText(this).apply {
            setText(prefs.getString("last", ""))
            hint = "rtsp://user:pass@IP:554/stream  atau  http://IP:8080/stream?key=..."
            setHintTextColor(alpha(fg, 0x55))
            setTextColor(fg)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            backgroundTintList = ColorStateList.valueOf(fg)
        }
        urlEt = et
        root.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        val row = LinearLayout(this)
        row.addView(btn("[play]") { play() }, lp())
        row.addView(btn("[stop]") { stopView(); status("berhenti") }, lp())
        row.addView(btn("[simpan]") { saveCam() }, lp())
        row.addView(btn("[daftar]") { listCams() }, lp())
        root.addView(row)

        val frame = FrameLayout(this).apply { setBackgroundColor(alpha(fg, 0x12)) }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val s = SurfaceView(this).apply { visibility = View.GONE }
        frame.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(s, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        img = iv
        sv = s
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })

        statusTv = mono("# siap. tempel link kamera lalu tekan [play]", 11f, alpha(fg, 0xAA)).apply { setPadding(0, dp(6), 0, 0) }
        root.addView(statusTv)
    }

    private fun status(s: String) {
        statusTv?.text = "# $s"
    }

    // ------------------------------------------------------------ mode kamera

    private fun updateCam() {
        val t = camInfo ?: return
        if (CamService.running) {
            val port = prefs.getInt("port", 8080)
            t.text = "● LIVE   viewer: ${CamService.clients.get()}\n\n" +
                    "link :\nhttp://${CamService.ip()}:$port/?key=${key()}\n\n" +
                    "stream:\nhttp://${CamService.ip()}:$port/stream?key=${key()}\n\n" +
                    "key  : ${key()}"
        } else {
            t.text = "○ OFF\n\nketuk [mulai] untuk menyiarkan kamera HP ini.\n\nkey: ${key()}"
        }
    }

    private fun startCam() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), 7)
            return
        }
        launchService()
    }

    private fun launchService() {
        val i = Intent(this, CamService::class.java)
            .putExtra("key", key())
            .putExtra("back", prefs.getBoolean("back", true))
            .putExtra("q", prefs.getInt("q", 1))
            .putExtra("rot", prefs.getInt("rot", 0))
            .putExtra("port", prefs.getInt("port", 8080))
        startForegroundService(i)
        h.postDelayed({ updateCam() }, 600)
    }

    private fun stopCam() {
        stopService(Intent(this, CamService::class.java))
        h.postDelayed({ updateCam() }, 400)
    }

    private fun restartIfRunning() {
        if (!CamService.running) return
        stopCam()
        h.postDelayed({ launchService() }, 900)
    }

    // ------------------------------------------------------------ mode pantau

    private fun play() {
        val url = urlEt?.text?.toString()?.trim() ?: ""
        if (url.isEmpty()) {
            toast("isi link dulu")
            return
        }
        prefs.edit().putString("last", url).apply()
        when {
            url.startsWith("rtsp://", true) -> startRtsp(url)
            url.startsWith("http://", true) || url.startsWith("https://", true) -> startMjpeg(url)
            else -> {
                toast("link harus diawali rtsp:// atau http://")
                return
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun stopView() {
        viewGen++
        try { player?.release() } catch (e: Exception) {}
        player = null
        img?.setImageDrawable(null)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startRtsp(url: String) {
        stopView()
        img?.visibility = View.GONE
        sv?.visibility = View.VISIBLE
        status("menghubungkan rtsp ...")
        try {
            val p = ExoPlayer.Builder(this).build()
            sv?.let { p.setVideoSurfaceView(it) }
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    status("gagal rtsp: ${error.errorCodeName}")
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) status("terhubung (rtsp)")
                }
            })
            val ms = RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .createMediaSource(MediaItem.fromUri(Uri.parse(url)))
            p.setMediaSource(ms)
            p.prepare()
            p.playWhenReady = true
            player = p
        } catch (e: Exception) {
            status("gagal rtsp: ${e.message}")
        }
    }

    private fun startMjpeg(url: String) {
        stopView()
        sv?.visibility = View.GONE
        img?.visibility = View.VISIBLE
        status("menghubungkan ...")
        val gen = viewGen
        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 10000
                if (conn.responseCode == 401) {
                    runOnUiThread { status("ditolak: key salah?") }
                    return@Thread
                }
                val ins = BufferedInputStream(conn.inputStream, 65536)
                var first = true
                while (gen == viewGen) {
                    val jpg = readFrame(ins) ?: break
                    val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: continue
                    val f = first
                    first = false
                    runOnUiThread {
                        if (gen == viewGen) {
                            img?.setImageBitmap(bmp)
                            if (f) status("terhubung (mjpeg)")
                        }
                    }
                }
                if (gen == viewGen) runOnUiThread { status("koneksi terputus") }
            } catch (e: Exception) {
                if (gen == viewGen) runOnUiThread { status("gagal: ${e.message}") }
            } finally {
                try { conn?.disconnect() } catch (e: Exception) {}
            }
        }.start()
    }

    private fun readFrame(i: InputStream): ByteArray? {
        var prev = -1
        while (true) {
            val b = i.read()
            if (b < 0) return null
            if (prev == 0xFF && b == 0xD8) break
            prev = b
        }
        val buf = ByteArrayOutputStream()
        buf.write(0xFF)
        buf.write(0xD8)
        prev = -1
        while (true) {
            val b = i.read()
            if (b < 0) return null
            buf.write(b)
            if (prev == 0xFF && b == 0xD9) return buf.toByteArray()
            prev = b
        }
    }

    private fun cams(): List<String> =
        (prefs.getString("cams", "") ?: "").split("\n").filter { it.isNotBlank() }

    private fun saveCam() {
        val url = urlEt?.text?.toString()?.trim() ?: ""
        if (url.isEmpty()) return
        val l = cams().toMutableList()
        l.remove(url)
        l.add(0, url)
        prefs.edit().putString("cams", l.take(10).joinToString("\n")).apply()
        toast("tersimpan")
    }

    private fun listCams() {
        val l = cams()
        if (l.isEmpty()) {
            toast("belum ada kamera tersimpan")
            return
        }
        pick("kamera tersimpan", l + "(hapus semua)") { w ->
            if (w == l.size) {
                prefs.edit().remove("cams").apply()
                toast("daftar dihapus")
            } else {
                urlEt?.setText(l[w])
                play()
            }
        }
    }

    // ------------------------------------------------------------ mod menu

    private fun modMenu() {
        pick("// MOD MENU", listOf("tema warna", "kualitas siaran", "rotasi tambahan", "port server", "key baru")) { w ->
            when (w) {
                0 -> pick("tema", listOf("matrix green", "amber", "cyber cyan", "red alert", "synth magenta")) { t ->
                    themeI = t
                    prefs.edit().putInt("theme", t).apply()
                    buildUi()
                }
                1 -> pick("kualitas", listOf("rendah (640px, hemat)", "sedang (960px)", "tinggi (1280px)")) { q ->
                    prefs.edit().putInt("q", q).apply()
                    restartIfRunning()
                }
                2 -> pick("rotasi (ubah kalau gambar miring)", listOf("0°", "90°", "180°", "270°")) { r ->
                    prefs.edit().putInt("rot", r * 90).apply()
                    restartIfRunning()
                }
                3 -> pick("port", listOf("8080", "8081", "8888", "9000")) { p ->
                    prefs.edit().putInt("port", intArrayOf(8080, 8081, 8888, 9000)[p]).apply()
                    restartIfRunning()
                }
                4 -> {
                    newKey()
                    toast("key baru dibuat, link lama tidak berlaku")
                    restartIfRunning()
                    updateCam()
                }
            }
        }
    }
}
