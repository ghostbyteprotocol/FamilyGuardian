package com.ayan.guardian

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.webkit.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.gms.location.*
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPerm: PermissionRequest? = null
    private lateinit var webView: WebView

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileUploadCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileUploadCallback = null
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val req = pendingWebPerm
        pendingWebPerm = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    private val kickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "FG_KICKED_RESET") {
                webView.evaluateJavascript("localStorage.clear(); location.reload();", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        if (!prefs.getString("adminUid", null).isNullOrEmpty()) {
            startForegroundServiceCompat()
        }

        checkForAppUpdate()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            request.grant(request.resources)
                        } else {
                            pendingWebPerm = request
                            cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        }
                    }
                }
                override fun onShowFileChooser(
                    wv: WebView?,
                    cb: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    fileUploadCallback = cb
                    fileChooserLauncher.launch("image/*")
                    return true
                }
            }
            addJavascriptInterface(WebBridge(), "Android")
            loadUrl("https://ghostbyteprotocol.github.io/FamilyGuardian/member.html")
        }
        setContentView(webView)

        val filter = IntentFilter("FG_KICKED_RESET")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(kickReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(kickReceiver, filter)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(kickReceiver) } catch (_: Exception) {}
    }

    private fun startForegroundServiceCompat() {
        try {
            val intent = Intent(this, GuardianService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        } catch (_: Exception) {}
    }

    private fun checkForAppUpdate() {
        Thread {
            try {
                val conn = URL("https://api.github.com/repos/ghostbyteprotocol/FamilyGuardian/releases/latest")
                    .openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 7000
                conn.readTimeout = 7000
                if (conn.responseCode != 200) return@Thread

                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.optString("tag_name", "")
                val remoteCode = tag.substringAfterLast(".").toIntOrNull() ?: return@Thread

                if (remoteCode > BuildConfig.VERSION_CODE) {
                    val assets = json.getJSONArray("assets")
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.getString("name") == "Member-App.apk") {
                            val dlUrl = asset.getString("browser_download_url")
                            runOnUiThread { promptUpdate(tag, dlUrl) }
                            break
                        }
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun promptUpdate(version: String, dlUrl: String) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Update Available ($version)")
            .setMessage("New version of Guardian Member is ready. Install directly over current app?")
            .setPositiveButton("Update Now") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(this, "Enable 'Allow from this source' first", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                } else {
                    downloadAndInstallApk(dlUrl)
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun downloadAndInstallApk(dlUrl: String) {
        Toast.makeText(this, "Downloading update...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(dir, "Member-App.apk")
                URL(dlUrl).openStream().use { inp ->
                    FileOutputStream(apkFile).use { out -> inp.copyTo(out) }
                }
                runOnUiThread {
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Update failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    inner class WebBridge {
        @SuppressLint("HardwareIds")
        @JavascriptInterface
        fun getDeviceId(): String {
            return Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "device_01"
        }

        @JavascriptInterface
        fun getDeviceModel(): String {
            val mfg = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
            val model = Build.MODEL
            return if (model.startsWith(mfg, ignoreCase = true)) model else "$mfg $model"
        }

        @JavascriptInterface
        fun getOsVersion(): String = "Android ${Build.VERSION.RELEASE}"

        @JavascriptInterface
        fun saveConfig(dbUrl: String, adminUid: String, pairToken: String) {
            getSharedPreferences("fg_prefs", MODE_PRIVATE).edit()
                .putString("dbUrl", dbUrl.trimEnd('/'))
                .putString("adminUid", adminUid)
                .putString("pairToken", pairToken)
                .apply()
            startForegroundServiceCompat()
        }

        @JavascriptInterface
        fun requestPermissions() {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.CAMERA
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this@MainActivity, perms.toTypedArray(), 101)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    102
                )
            }

            if (!Settings.canDrawOverlays(this@MainActivity)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }

        @JavascriptInterface
        fun requestDeviceAdmin() {
            val comp = ComponentName(this@MainActivity, GuardianAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Blocks unauthorized uninstall and enables remote lock.")
            }
            startActivity(intent)
        }

        @JavascriptInterface
        fun requestBattery() {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }

        @JavascriptInterface
        fun hideApp() {
            runOnUiThread {
                packageManager.setComponentEnabledSetting(
                    ComponentName(this@MainActivity, "$packageName.LauncherAlias"),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
                Toast.makeText(this@MainActivity, "App hidden! Only Admin can unhide.", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
}

class GuardianService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var isRinging = false
    private var liveVol = 100
    private var allowStop = false
    private var lastLat = 0.0
    private var lastLng = 0.0
    private var highFreqGps = false
    private var locationCallback: LocationCallback? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (locationCallback == null) startGpsTracking(highFreqGps)
            syncWithFirebase()
            handler.postDelayed(this, 2500)
        }
    }

    private val volLockRunnable = object : Runnable {
        override fun run() {
            if (isRinging) {
                try {
                    val am = getSystemService(AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                    val target = ((liveVol.coerceIn(0, 100) / 100.0) * max).toInt()
                    am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
                } catch (_: Exception) {}
                handler.postDelayed(this, 250)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("fg_ch", "Safety Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, "fg_ch")
            .setContentTitle("Family Guardian Active")
            .setContentText("Device safety & location sync running")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
        try {
            startForeground(1, notif)
        } catch (_: Exception) {}

        startGpsTracking(false)
        handler.post(pollRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking(fastMode: Boolean) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val client = LocationServices.getFusedLocationProviderClient(this)
        locationCallback?.let { client.removeLocationUpdates(it) }

        val interval = if (fastMode) 3000L else 30000L
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, interval)
            .setMinUpdateIntervalMillis(if (fastMode) 2000L else 15000L)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(res: LocationResult) {
                res.lastLocation?.let {
                    lastLat = it.latitude
                    lastLng = it.longitude
                }
            }
        }
        client.requestLocationUpdates(req, locationCallback!!, Looper.getMainLooper())
    }

    @SuppressLint("HardwareIds")
    private fun syncWithFirebase() {
        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        val dbUrl = prefs.getString("dbUrl", null) ?: return
        val adminUid = prefs.getString("adminUid", null) ?: return
        val devId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "device_01"

        Thread {
            try {
                // 1. Push Real Device Model, OS, Battery & Location
                val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val mfg = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
                val model = Build.MODEL
                val fullModel = if (model.startsWith(mfg, ignoreCase = true)) model else "$mfg $model"

                val infoJson = JSONObject().apply {
                    put("deviceName", fullModel)
                    put("osVersion", "Android ${Build.VERSION.RELEASE}")
                    put("battery", bat)
                    put("lastSeen", System.currentTimeMillis())
                }
                httpRequest("$dbUrl/admins/$adminUid/devices/$devId/info.json", "PATCH", infoJson.toString())

                if (lastLat != 0.0) {
                    val locJson = JSONObject().apply {
                        put("lat", lastLat)
                        put("lng", lastLng)
                    }
                    httpRequest("$dbUrl/admins/$adminUid/devices/$devId/location.json", "PATCH", locJson.toString())
                }

                // 2. Read Profile & Ringtone Meta
                val profRaw = URL("$dbUrl/admins/$adminUid/profile.json").readText()
                if (profRaw != "null") {
                    val profObj = JSONObject(profRaw)
                    val mapOpen = profObj.optBoolean("liveMapOpen", false)
                    if (mapOpen != highFreqGps) {
                        highFreqGps = mapOpen
                        handler.post { startGpsTracking(highFreqGps) }
                    }
                }

                val metaRaw = URL("$dbUrl/admins/$adminUid/ringtoneMeta.json").readText()
                if (metaRaw != "null") {
                    val metaObj = JSONObject(metaRaw)
                    val mode = metaObj.optString("mode", "DEFAULT")
                    val ver = metaObj.optLong("version", 0L)
                    val localFile = File(filesDir, "custom.mp3")

                    if (mode == "DEFAULT") {
                        if (localFile.exists()) localFile.delete()
                        prefs.edit().putLong("toneVer", ver).apply()
                    } else if (mode == "CUSTOM" && ver != prefs.getLong("toneVer", 0L)) {
                        val b64Raw = URL("$dbUrl/admins/$adminUid/ringtoneData/base64.json").readText().trim('"')
                        if (b64Raw.isNotEmpty() && b64Raw != "null") {
                            val pureBase64 = b64Raw.substringAfter(",")
                            val audioBytes = Base64.decode(pureBase64, Base64.DEFAULT)
                            FileOutputStream(localFile).use { it.write(audioBytes) }
                            prefs.edit().putLong("toneVer", ver).apply()
                        }
                    }
                }

                // 3. Read Device Controls & Ring State
                val devRaw = URL("$dbUrl/admins/$adminUid/devices/$devId.json").readText()
                if (devRaw == "null") return@Thread
                val devObj = JSONObject(devRaw)

                val ctrl = devObj.optJSONObject("controls")
                val ring = devObj.optJSONObject("ring")

                if (ctrl != null) {
                    val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val comp = ComponentName(this, GuardianAdminReceiver::class.java)

                    // Check if Admin Kicked this device
                    if (ctrl.optBoolean("isKicked", false)) {
                        if (dpm.isAdminActive(comp)) dpm.removeActiveAdmin(comp)
                        handler.post {
                            packageManager.setComponentEnabledSetting(
                                ComponentName(this, "$packageName.LauncherAlias"),
                                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                                PackageManager.DONT_KILL_APP
                            )
                        }
                        httpRequest("$dbUrl/admins/$adminUid/devices/$devId.json", "DELETE", null)
                        prefs.edit().clear().commit()
                        sendBroadcast(Intent("FG_KICKED_RESET").apply { setPackage(packageName) })
                        stopSelf()
                        return@Thread
                    }

                    // Uninstall Block / Unblock
                    if (!ctrl.optBoolean("uninstallBlocked", true) && dpm.isAdminActive(comp)) {
                        dpm.removeActiveAdmin(comp)
                    }

                    // Unhide App Icon if Admin toggled Show
                    if (!ctrl.optBoolean("isHidden", false)) {
                        handler.post {
                            packageManager.setComponentEnabledSetting(
                                ComponentName(this, "$packageName.LauncherAlias"),
                                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                                PackageManager.DONT_KILL_APP
                            )
                        }
                    }

                    // Remote Lock
                    val lockTs = ctrl.optLong("remoteLockTrigger", 0L)
                    if (lockTs > prefs.getLong("lastLock", 0L) && dpm.isAdminActive(comp)) {
                        prefs.edit().putLong("lastLock", lockTs).apply()
                        dpm.lockNow()
                    }

                    allowStop = ctrl.optBoolean("allowMemberStop", false)
                    sendBroadcast(Intent("FG_STOP_STATE").apply {
                        setPackage(packageName)
                        putExtra("allow", allowStop)
                    })
                }

                if (ring != null) {
                    val shouldRing = ring.optBoolean("shouldRing", false)
                    liveVol = ring.optInt("liveVolume", 100)
                    handler.post {
                        if (shouldRing && !isRinging) startAlarm()
                        else if (!shouldRing && isRinging) stopAlarm()
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun startAlarm() {
        isRinging = true
        handler.post(volLockRunnable)
        try {
            mediaPlayer?.release()
            val file = File(filesDir, "custom.mp3")
            val uri = if (file.exists() && file.length() > 0) Uri.fromFile(file) else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@GuardianService, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) {}

        startActivity(Intent(this, AlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("allow", allowStop)
        })
    }

    private fun stopAlarm() {
        isRinging = false
        handler.removeCallbacks(volLockRunnable)
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        sendBroadcast(Intent("FG_CLOSE_ALARM").apply { setPackage(packageName) })
    }

    private fun httpRequest(urlStr: String, method: String, jsonBody: String?) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = method
        if (jsonBody != null) {
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(jsonBody.toByteArray()) }
        }
        conn.responseCode
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
}

class AlarmActivity : AppCompatActivity() {
    private lateinit var stopBtn: Button
    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == "FG_CLOSE_ALARM") finish()
            if (i?.action == "FG_STOP_STATE") {
                stopBtn.visibility = if (i.getBooleanExtra("allow", false)) View.VISIBLE else View.GONE
            }
        }
    }

    @SuppressLint("HardwareIds")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            setPadding(48, 48, 48, 48)
        }
        val txt = TextView(this).apply {
            text = "GUARDIAN EMERGENCY RING"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 36)
        }
        stopBtn = Button(this).apply {
            text = "STOP RINGING"
            visibility = if (intent.getBooleanExtra("allow", false)) View.VISIBLE else View.GONE
            setOnClickListener {
                val p = getSharedPreferences("fg_prefs", MODE_PRIVATE)
                val dbUrl = p.getString("dbUrl", "") ?: ""
                val uid = p.getString("adminUid", "") ?: ""
                val devId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "device_01"
                Thread {
                    try {
                        val c = URL("$dbUrl/admins/$uid/devices/$devId/ring.json").openConnection() as HttpURLConnection
                        c.requestMethod = "PATCH"
                        c.setRequestProperty("Content-Type", "application/json")
                        c.doOutput = true
                        c.outputStream.use { it.write("""{"shouldRing":false}""".toByteArray()) }
                        c.responseCode
                    } catch (_: Exception) {}
                }.start()
            }
        }
        root.addView(txt)
        root.addView(stopBtn)
        setContentView(root)

        val f = IntentFilter().apply {
            addAction("FG_CLOSE_ALARM")
            addAction("FG_STOP_STATE")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(rx, f, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(rx, f)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(rx)
    }
}

class GuardianAdminReceiver : DeviceAdminReceiver()

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!context.getSharedPreferences("fg_prefs", Context.MODE_PRIVATE).getString("adminUid", null).isNullOrEmpty()) {
            val i = Intent(context, GuardianService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
        }
    }
}
