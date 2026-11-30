package fr.dysto.cam360

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Écran de test : connexion, live H.264, photo 360° et visionneuse sphérique. */
class MainActivity : Activity() {

    private companion object {
        const val ACTION_PERM = "fr.dysto.cam360.USB_PERMISSION"
        const val REQ_PICK = 42
    }

    private lateinit var usb: UsbManager
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var imageView: ImageView
    private lateinit var textureView: TextureView
    private lateinit var liveButton: Button
    private lateinit var recButton: Button
    private lateinit var streamButton: Button
    private lateinit var urlField: EditText
    private lateinit var keyField: EditText
    @Volatile private var streaming = false
    private var audioStream: AudioStreamer? = null
    private var askedMic = false
    @Volatile private var pipe: GlPipeline? = null
    private val recLock = Any()
    private var recUri: Uri? = null

    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var cam: HaCam? = null

    @Volatile private var live = false
    private var flipped = false
    private var lastPhotoUri: Uri? = null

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
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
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

    // ------------------------------------------------------------------ interface

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun row(vararg b: Button) = LinearLayout(this).apply {
        b.forEach { addView(it) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(36), dp(12), dp(12))
        }

        statusView = TextView(this).apply { text = "Non connecté"; textSize = 16f }
        root.addView(statusView)

        liveButton = button("Live ▶") { toggleLive() }
        root.addView(row(button("Connexion") { connect() }, liveButton))
        root.addView(row(button("Photo") { takePhoto() }, button("Voir 360°") { viewLast() }))
        recButton = button("Enregistrer ●") { toggleRec() }
        root.addView(row(recButton))
        root.addView(row(button("Retourner 180°") { flip() }, button("Ouvrir une photo") { pickImage() }))
        root.addView(row(button("Sonder la caméra") { probeCamera() }))

        val prefs = getSharedPreferences("cam360", Context.MODE_PRIVATE)
        urlField = EditText(this).apply {
            hint = "rtmp://live.restream.io/live"
            setText(prefs.getString("url", "rtmp://live.restream.io/live"))
            setSingleLine(true)
            textSize = 13f
        }
        keyField = EditText(this).apply {
            hint = "Clé de stream (Restream)"
            setText(prefs.getString("key", ""))
            setSingleLine(true)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(urlField)
        root.addView(keyField)
        streamButton = button("Diffuser ●") { toggleStream() }
        root.addView(row(streamButton))

        val w = resources.displayMetrics.widthPixels - dp(24)
        val box = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(w, w / 2)
        }
        textureView = TextureView(this)
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        box.addView(textureView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(imageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(box)

        logView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply {
            addView(logView)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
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

    private fun flip() {
        flipped = !flipped
        val r = if (flipped) 180f else 0f
        textureView.rotation = r
        imageView.rotation = r
    }

    // ------------------------------------------------------------------ actions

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
            return
        }
        val st = textureView.surfaceTexture
        if (!textureView.isAvailable || st == null) return log("Zone vidéo pas prête, réessaie")
        live = true
        liveButton.text = "Live ■"
        imageView.visibility = View.INVISIBLE
        io.execute {
            val gl = GlPipeline(st, this::log)
            val surface = gl.inputSurface
            if (surface == null) {
                log("Initialisation OpenGL échouée")
                gl.release()
                live = false
                runOnUiThread {
                    liveButton.text = "Live ▶"
                    imageView.visibility = View.VISIBLE
                }
                return@execute
            }
            pipe = gl
            val dec = LiveDecoder(surface, this::log)
            if (c.startLiveView()) {
                var frames = 0
                var t0 = System.currentTimeMillis()
                while (live) {
                    val f = c.liveFrame() ?: break
                    if (f.isEmpty()) {
                        Thread.sleep(30)
                        continue
                    }
                    dec.feed(f)
                    frames++
                    val now = System.currentTimeMillis()
                    if (now - t0 >= 2000) {
                        status("Live : %.1f img/s".format(frames * 1000f / (now - t0)))
                        frames = 0
                        t0 = now
                    }
                }
                c.stopLiveView()
            }
            live = false
            stopRecording()
            synchronized(recLock) { stopStreamUi() }
            dec.release()
            pipe = null
            gl.release()
            runOnUiThread {
                liveButton.text = "Live ▶"
                imageView.visibility = View.VISIBLE
            }
            status("Connecté à la caméra")
        }
    }

    private fun probeCamera() {
        val c = cam ?: return log("Pas connecté")
        if (live) return log("Arrête le live avant la sonde")
        io.execute { c.probe() }
    }

    private fun toggleStream() {
        if (!streaming && !askedMic && Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            askedMic = true
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 7)
            log("Autorise le micro, puis appuie de nouveau sur Diffuser")
            return
        }
        Thread {
            synchronized(recLock) {
                if (streaming) {
                    stopStreamUi()
                    return@Thread
                }
                val g = pipe
                if (!live || g == null) return@Thread log("Lance d'abord le live")
                if (recUri != null) return@Thread log("Arrête l'enregistrement avant de diffuser")
                val url = urlField.text.toString().trim()
                val key = keyField.text.toString().trim()
                if (key.isEmpty()) return@Thread log("Saisis la clé de stream")
                getSharedPreferences("cam360", Context.MODE_PRIVATE).edit()
                    .putString("url", url).putString("key", key).apply()
                val pub = RtmpPublisher(this::log)
                if (!pub.connect(url, key)) return@Thread
                if (g.startStreaming(pub)) {
                    streaming = true
                    audioStream = AudioStreamer(pub, this::log).also { it.start() }
                    runOnUiThread { streamButton.text = "Stop diffusion ■" }
                    log("Diffusion en cours")
                } else {
                    pub.close()
                }
            }
        }.start()
    }

    private fun stopStreamUi() {
        if (!streaming) return
        streaming = false
        audioStream?.stop()
        audioStream = null
        pipe?.stopRecording()
        runOnUiThread { streamButton.text = "Diffuser ●" }
    }

    private fun toggleRec() {
        Thread {
            synchronized(recLock) {
                if (recUri != null) finishRec() else startRec()
            }
        }.start()
    }

    private fun startRec() {
        val g = pipe
        if (!live || g == null) return log("Lance d'abord le live")
        if (streaming) return log("Arrête la diffusion avant d'enregistrer")
        try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "cam360_video_${stamp()}.mp4")
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Cam360")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                ?: return log("Création du fichier vidéo impossible")
            val p = contentResolver.openFileDescriptor(u, "rw")
            if (p == null) {
                contentResolver.delete(u, null, null)
                return log("Ouverture du fichier vidéo impossible")
            }
            if (g.startRecording(p)) {
                recUri = u
                runOnUiThread { recButton.text = "Stop ■" }
                log("Enregistrement démarré (couleurs corrigées)")
            } else {
                contentResolver.delete(u, null, null)
            }
        } catch (e: Exception) {
            log("Erreur enregistrement : ${e.message}")
        }
    }

    private fun finishRec() {
        val u = recUri ?: return
        recUri = null
        pipe?.stopRecording()
        try {
            val v = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            contentResolver.update(u, v, null, null)
            log("Vidéo enregistrée dans Téléchargements/Cam360")
        } catch (e: Exception) {
            log("Erreur finalisation vidéo : ${e.message}")
        }
        runOnUiThread { recButton.text = "Enregistrer ●" }
    }

    private fun stopRecording() {
        synchronized(recLock) { finishRec() }
    }

    private fun takePhoto() {
        val c = cam ?: return log("Pas connecté")
        if (live) return log("Arrête le live avant la photo")
        io.execute {
            status("Prise de vue…")
            val p = c.takePicture(0) { t ->
                saveDownload("cam360_miniature_${stamp()}.jpg", "image/jpeg", t)
            }
            if (p == null) {
                status("Photo échouée (voir le journal)")
                return@execute
            }
            val name = stamp()
            lastPhotoUri = saveDownload("cam360_photo_$name.jpg", "image/jpeg", p)
            // La photo de la caméra est déjà assemblée proprement : on la garde telle quelle.
            val o = BitmapFactory.Options().apply { inSampleSize = 2 }
            val small = BitmapFactory.decodeByteArray(p, 0, p.size, o)
            if (small != null) runOnUiThread { imageView.setImageBitmap(small) }
            status("Photo enregistrée dans Téléchargements/Cam360")
        }
    }

    private fun viewLast() {
        val u = lastPhotoUri ?: return pickImage()
        openViewer(u, false)
    }

    @Suppress("DEPRECATION")
    private fun pickImage() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(i, REQ_PICK)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            data?.data?.let { openViewer(it, false) }
        }
    }

    private fun decodeForGl(uri: Uri, fix: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var s = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / s > 4096) s *= 2
        val o = BitmapFactory.Options().apply { inSampleSize = s; inMutable = true }
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) } ?: return null
        return if (fix) SeamFix.apply(bmp) else bmp
    }

    private fun openViewer(uri: Uri, fix: Boolean) {
        val bmp = decodeForGl(uri, fix) ?: return log("Image illisible")
        log("Visionneuse 360° : ${bmp.width}x${bmp.height}")
        val pano = PanoView(this, bmp, flipped)
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(pano)
        d.setOnDismissListener { pano.onPause() }
        d.show()
        pano.onResume()
    }

    // ------------------------------------------------------------------ fichiers

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun saveDownload(name: String, mime: String, data: ByteArray): Uri? {
        return try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Cam360")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            if (uri == null) {
                log("Sauvegarde impossible : $name")
                return null
            }
            contentResolver.openOutputStream(uri)?.use { it.write(data) }
            log("Enregistré : Téléchargements/Cam360/$name (${data.size} o)")
            uri
        } catch (e: Exception) {
            log("Erreur de sauvegarde : ${e.message}")
            null
        }
    }
}
