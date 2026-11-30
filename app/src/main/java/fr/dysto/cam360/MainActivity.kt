package fr.dysto.cam360

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Écran de test : connexion, aperçu live, photo, et sauvegarde des données brutes pour analyse. */
class MainActivity : Activity() {

    private companion object {
        const val ACTION_PERM = "fr.dysto.cam360.USB_PERMISSION"
    }

    private lateinit var usb: UsbManager
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var imageView: ImageView
    private lateinit var liveButton: Button

    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var cam: HaCam? = null

    @Volatile private var live = false
    @Volatile private var lastFrame: ByteArray? = null
    private var firstFrameSaved = false

    private val permReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(ctx: Context, i: Intent) {
            if (i.action != ACTION_PERM) return
            val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) {
                openCamera(dev)
            } else {
                log("Permission USB refusée")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()

        val filter = IntentFilter(ACTION_PERM)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permReceiver, filter)
        }
        log("Prêt. Branche la caméra puis appuie sur « Connexion ».")
    }

    override fun onDestroy() {
        live = false
        unregisterReceiver(permReceiver)
        io.execute { cam?.close() }
        io.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- interface

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(36), dp(12), dp(12))
        }

        statusView = TextView(this).apply { text = "Non connecté"; textSize = 16f }
        root.addView(statusView)

        liveButton = button("Live ▶") { toggleLive() }
        val row1 = LinearLayout(this).apply {
            addView(button("Connexion") { connect() })
            addView(liveButton)
        }
        val row2 = LinearLayout(this).apply {
            addView(button("Photo") { takePhoto() })
            addView(button("Sauver trame") { saveLastFrame() })
        }
        root.addView(row1)
        root.addView(row2)

        imageView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200),
            )
        }
        root.addView(imageView)

        logView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply {
            addView(logView)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        root.addView(logScroll)
        setContentView(root)
    }

    private fun log(msg: String) {
        android.util.Log.d("Cam360", msg)
        runOnUiThread {
            logView.append(msg + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun status(msg: String) = runOnUiThread { statusView.text = msg }

    // ---------------------------------------------------------------- actions

    private fun connect() {
        if (cam != null) {
            log("Déjà connecté")
            return
        }
        val dev = usb.deviceList.values.firstOrNull {
            it.vendorId == HaCam.VID && it.productId == HaCam.PID
        }
        if (dev == null) {
            log("Caméra 12D1:109B introuvable. Câble branché ? (périphériques vus : ${usb.deviceList.size})")
            return
        }
        if (usb.hasPermission(dev)) {
            openCamera(dev)
        } else {
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_PERM).setPackage(packageName), PendingIntent.FLAG_MUTABLE,
            )
            log("Demande de permission USB…")
            usb.requestPermission(dev, pi)
        }
    }

    private fun openCamera(dev: UsbDevice) {
        io.execute {
            val c = HaCam(usb, dev, this::log)
            if (!c.open()) {
                status("Échec ouverture USB")
                return@execute
            }
            if (!c.initComm()) {
                status("Échec initialisation caméra")
                c.close()
                return@execute
            }
            cam = c
            c.startKeepalive()
            log("Infos caméra : ${HaCam.hex(c.cameraInfo(), 80)}")
            status("Connecté à la caméra")
        }
    }

    private fun toggleLive() {
        val c = cam ?: return log("Pas connecté")
        if (live) {
            live = false
            liveButton.text = "Live ▶"
            return
        }
        live = true
        liveButton.text = "Live ■"
        io.execute {
            if (!c.startLiveView()) {
                live = false
                runOnUiThread { liveButton.text = "Live ▶" }
                return@execute
            }
            var frames = 0
            var t0 = System.currentTimeMillis()
            var warnedFormat = false
            var empties = 0
            while (live) {
                val f = c.liveFrame() ?: break
                if (f.isEmpty()) {
                    // La caméra n'a pas encore d'image prête : on réessaie sans rien afficher.
                    if (empties++ % 50 == 0) log("Trame vide reçue ($empties)")
                    Thread.sleep(40)
                    continue
                }
                empties = 0
                lastFrame = f
                val bmp = BitmapFactory.decodeByteArray(f, 0, f.size)
                if (bmp != null) {
                    runOnUiThread { imageView.setImageBitmap(bmp) }
                } else if (!warnedFormat) {
                    warnedFormat = true
                    log("Image non décodable comme JPEG/PNG. Début : ${HaCam.hex(f, 16)}")
                }
                if (!firstFrameSaved) {
                    firstFrameSaved = true
                    saveDownload("cam360_premiere_trame_${stamp()}.bin", "application/octet-stream", f)
                }
                frames++
                val now = System.currentTimeMillis()
                if (now - t0 >= 2000) {
                    status("Live : %.1f img/s".format(frames * 1000f / (now - t0)))
                    frames = 0
                    t0 = now
                }
            }
            live = false
            c.stopLiveView()
            runOnUiThread { liveButton.text = "Live ▶" }
            status("Connecté à la caméra")
        }
    }

    private fun takePhoto() {
        val c = cam ?: return log("Pas connecté")
        if (live) return log("Arrête le live avant la photo")
        io.execute {
            status("Prise de vue…")
            val p = c.takePicture(0) { t ->
                val tj = t.size > 2 && t[0] == 0xFF.toByte() && t[1] == 0xD8.toByte()
                saveDownload(
                    "cam360_miniature_${stamp()}." + if (tj) "jpg" else "bin",
                    if (tj) "image/jpeg" else "application/octet-stream",
                    t,
                )
            }
            if (p == null) {
                status("Photo échouée (voir le journal)")
                return@execute
            }
            val jpeg = p.size > 2 && p[0] == 0xFF.toByte() && p[1] == 0xD8.toByte()
            val ext = if (jpeg) "jpg" else "bin"
            saveDownload("cam360_photo_${stamp()}.$ext", if (jpeg) "image/jpeg" else "application/octet-stream", p)
            BitmapFactory.decodeByteArray(p, 0, p.size)?.let { bmp ->
                runOnUiThread { imageView.setImageBitmap(bmp) }
            }
            status("Photo enregistrée dans Téléchargements/Cam360")
        }
    }

    private fun saveLastFrame() {
        val f = lastFrame ?: return log("Aucune trame en mémoire (lance le live d'abord)")
        io.execute { saveDownload("cam360_trame_${stamp()}.bin", "application/octet-stream", f) }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun saveDownload(name: String, mime: String, data: ByteArray) {
        try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Cam360")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            if (uri == null) {
                log("Sauvegarde impossible : $name")
                return
            }
            contentResolver.openOutputStream(uri)?.use { it.write(data) }
            log("Enregistré : Téléchargements/Cam360/$name (${data.size} o)")
        } catch (e: Exception) {
            log("Erreur de sauvegarde : ${e.message}")
        }
    }
}
