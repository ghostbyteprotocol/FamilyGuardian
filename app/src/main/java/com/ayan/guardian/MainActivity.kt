package com.ayan.guardian

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.*
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.gms.location.*
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPerm: PermissionRequest? = null
    private var webView: WebView? = null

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
                webView?.evaluateJavascript("localStorage.clear(); location.reload();", null)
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

        checkForAppUpdate(silent = true)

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

    override fun onResume() {
        super.onResume()
        triggerJsRefresh()
        if (!getSharedPreferences("fg_prefs", MODE_PRIVATE).getString("adminUid", null).isNullOrEmpty()) {
            startForegroundServiceCompat()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) triggerJsRefresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        triggerJsRefresh()
        if (requestCode == 101 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 102)
        }
    }

    private fun triggerJsRefresh() {
        webView?.evaluateJavascript("if (window.refreshPermissions) refreshPermissions();", null)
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

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains("$packageName/")
    }

    private fun checkForAppUpdate(silent: Boolean) {
        if (!silent) Toast.makeText(this, "Checking for updates...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val conn = URL("https://api.github.com/repos/ghostbyteprotocol/FamilyGuardian/releases/latest")
                    .openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                if (conn.responseCode != 200) return@Thread

                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.optString("tag_name", "").trim()
                val remoteClean = tag.removePrefix("v").trim()
                val remoteCode = remoteClean.substringAfterLast(".").toLongOrNull() ?: return@Thread

                val pInfo = packageManager.getPackageInfo(packageName, 0)
                val localCode = PackageInfoCompat.getLongVersionCode(pInfo)
                val localClean = (pInfo.versionName ?: "").removePrefix("v").trim()

                val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
                val skippedTag = prefs.getString("skipped_update_tag", "") ?: ""

                val isNewer = (remoteCode > localCode) && (remoteClean != localClean)
                if (isNewer && (!silent || skippedTag != tag)) {
                    val assets = json.getJSONArray("assets")
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.getString("name") == "Member-App.apk") {
                            val dlUrl = asset.getString("browser_download_url")
                            runOnUiThread { promptUpdate(tag, dlUrl) }
                            return@Thread
                        }
                    }
                } else if (!silent) {
                    runOnUiThread {
                        Toast.makeText(this, "App is up to date (v$localClean)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun promptUpdate(version: String, dlUrl: String) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Update Available ($version)")
            .setMessage("New version ready. Install directly over existing app?")
            .setPositiveButton("Update Now") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(this, "Allow 'Smart Calendar' to install updates", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                } else {
                    downloadAndInstallApk(dlUrl)
                }
            }
            .setNegativeButton("Later") { _, _ ->
                getSharedPreferences("fg_prefs", MODE_PRIVATE).edit()
                    .putString("skipped_update_tag", version)
                    .apply()
            }
            .show()
    }

    private fun downloadAndInstallApk(dlUrl: String) {
        Toast.makeText(this, "Downloading update...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(dir, "Member-App.apk")
                if (apkFile.exists()) apkFile.delete()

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
                .putBoolean("uninstallBlocked", true)
                .apply()
            startForegroundServiceCompat()
        }

        @JavascriptInterface
        fun getPermissionStatus(): String {
            val loc = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val bgLoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
            } else true
            val overlay = Settings.canDrawOverlays(this@MainActivity)
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = dpm.isAdminActive(ComponentName(this@MainActivity, GuardianAdminReceiver::class.java))
            val acc = isAccessibilityEnabled()
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val bat = pm.isIgnoringBatteryOptimizations(packageName)
            val inst = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) packageManager.canRequestPackageInstalls() else true

            return JSONObject().apply {
                put("location", loc)
                put("bgLocation", bgLoc)
                put("overlay", overlay)
                put("admin", admin)
                put("accessibility", acc)
                put("battery", bat)
                put("install", inst)
            }.toString()
        }

        @JavascriptInterface
        fun requestLocationPerm() {
            val hasFine = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine) {
                val perms = mutableListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.CAMERA
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                ActivityCompat.requestPermissions(this@MainActivity, perms.toTypedArray(), 101)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasBg = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
                if (!hasBg) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Tap Permissions → Location → Allow all the time", Toast.LENGTH_LONG).show()
                    }
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }

        @JavascriptInterface
        fun requestOverlayPerm() {
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Select 'Smart Calendar' and turn ON", Toast.LENGTH_LONG).show()
                }
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }

        @JavascriptInterface
        fun requestDeviceAdmin() {
            getSharedPreferences("fg_prefs", MODE_PRIVATE).edit()
                .putLong("pauseGuardUntil", System.currentTimeMillis() + 25000L)
                .apply()
            val comp = ComponentName(this@MainActivity, GuardianAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Protects Smart Calendar and enables remote lock.")
            }
            startActivity(intent)
        }

        @JavascriptInterface
        fun requestAccessibilityPerm() {
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Turn ON 'Smart Calendar' under Installed/Downloaded Services", Toast.LENGTH_LONG).show()
            }
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        @JavascriptInterface
        fun requestBattery() {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }

        @JavascriptInterface
        fun requestInstallPerm() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
    }
}

class GuardAccessibilityService : AccessibilityService() {
    companion object {
        var instance: GuardAccessibilityService? = null
    }

    private var lastOurSettingsPageTs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Also ensure GuardianService stays alive whenever Accessibility service is active
        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        if (!prefs.getString("adminUid", null).isNullOrEmpty() && GuardianService.instance == null) {
            try {
                val i = Intent(this, GuardianService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("uninstallBlocked", true)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try { disableSelf() } catch (_: Exception) {}
            }
            return
        }
        if (System.currentTimeMillis() < prefs.getLong("pauseGuardUntil", 0L)) return

        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName) return

        val lowerPkg = pkg.lowercase()
        if (lowerPkg.contains("chrome") || lowerPkg.contains("browser") || lowerPkg.contains("firefox") || lowerPkg.contains("opera") || lowerPkg.contains("brave") || lowerPkg.contains("edge")) {
            return
        }

        val root = rootInActiveWindow ?: return
        val dump = mutableListOf<String>()
        collectTexts(root, dump)
        if (dump.isEmpty()) return

        val joined = dump.joinToString(" ").lowercase()

        val isSystemOrInstaller = lowerPkg == "com.android.settings" ||
            lowerPkg.contains("packageinstaller") ||
            lowerPkg.contains("securitycenter") ||
            lowerPkg.contains("appdetail") ||
            lowerPkg.contains("permissioncontroller") ||
            lowerPkg.contains("safecenter") ||
            lowerPkg.contains("iqoo.secure")

        val isAccessibilityMainList = joined.contains("screen readers") || joined.contains("interaction controls")
        val mentionsOurApp = joined.contains("smart calendar") || joined.contains(packageName.lowercase())

        if (isSystemOrInstaller && !isAccessibilityMainList && mentionsOurApp) {
            lastOurSettingsPageTs = System.currentTimeMillis()
        }

        if (mentionsOurApp && !isAccessibilityMainList) {
            val isUninstallScreen = joined.contains("uninstall") ||
                joined.contains("delete app") ||
                joined.contains("remove app") ||
                joined.contains("do you want to uninstall") ||
                joined.contains("uninstall this app")
            if (isUninstallScreen) {
                kickOutWithToast()
                return
            }
        }

        val inOurSettingsContext = isSystemOrInstaller && (mentionsOurApp || (System.currentTimeMillis() - lastOurSettingsPageTs < 20000L))
        if (!inOurSettingsContext) return

        val overlayGranted = Settings.canDrawOverlays(this)
        val installGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) packageManager.canRequestPackageInstalls() else true
        val notifGranted = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val fineLocGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bgLocGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else true
        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batGranted = pm.isIgnoringBatteryOptimizations(packageName)

        if (joined.contains("display over other apps") && overlayGranted) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || hasUncheckedSwitch(root)) {
                kickOutWithToast()
                return
            }
        }

        if (joined.contains("install unknown apps") && installGranted) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || hasUncheckedSwitch(root)) {
                kickOutWithToast()
                return
            }
        }

        if ((joined.contains("all smart calendar notifications") || joined.contains("calendar reminders")) && notifGranted) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || hasUncheckedSwitch(root)) {
                kickOutWithToast()
                return
            }
        }

        if ((joined.contains("battery usage") || joined.contains("background usage")) && batGranted) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                kickOutWithToast()
                return
            }
        }

        if (lowerPkg.contains("permissioncontroller") || joined.contains("location permission") || joined.contains("camera permission")) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                val clickedStr = extractClickText(event)
                val blockingLoc = fineLocGranted && (
                    clickedStr.contains("don't allow") ||
                    clickedStr.contains("ask every time") ||
                    (bgLocGranted && clickedStr.contains("only while using"))
                )
                val blockingCam = camGranted && (
                    clickedStr.contains("don't allow") ||
                    clickedStr.contains("ask every time")
                )
                if (blockingLoc || blockingCam) {
                    kickOutWithToast()
                    return
                }
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val clickedStr = extractClickText(event)
            if (clickedStr.contains("clear cache")) return

            val forbiddenClick = clickedStr.contains("uninstall") ||
                clickedStr.contains("force stop") ||
                clickedStr.contains("clear storage") ||
                clickedStr.contains("clear data") ||
                clickedStr.contains("delete app data") ||
                clickedStr.contains("deactivate") ||
                clickedStr.contains("remove active admin") ||
                clickedStr.contains("use smart calendar")

            if (forbiddenClick) {
                kickOutWithToast()
                return
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val isDangerousDialog = joined.contains("force stop") ||
                joined.contains("delete app data") ||
                joined.contains("clear app storage") ||
                joined.contains("clear all data") ||
                joined.contains("deactivate this device admin") ||
                joined.contains("turn off smart calendar") ||
                joined.contains("stop smart calendar")
            if (isDangerousDialog) {
                kickOutWithToast()
            }
        }
    }

    private fun extractClickText(event: AccessibilityEvent): String {
        val list = mutableListOf<String>()
        collectTexts(event.source, list)
        event.text?.forEach { list.add(it.toString()) }
        return list.joinToString(" ").lowercase()
    }

    private fun hasUncheckedSwitch(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val cls = node.className?.toString() ?: ""
        if ((cls.contains("Switch") || cls.contains("ToggleButton")) && node.isCheckable && !node.isChecked) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasUncheckedSwitch(node.getChild(i))) return true
        }
        return false
    }

    private fun kickOutWithToast() {
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_HOME)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, "Protected by Family Guardian Admin", Toast.LENGTH_SHORT).show()
        }
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.let { out.add(it) }
        node.contentDescription?.toString()?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), out)
        }
    }

    override fun onInterrupt() {}
}

class GuardianService : Service() {

    companion object {
        var instance: GuardianService? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isRinging = false
    private var liveVol = 100
    private var allowStop = false
    private var customRingMsg = ""
    private var lastLat = 0.0
    private var lastLng = 0.0
    private var highFreqGps = false
    private var locationCallback: LocationCallback? = null

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            pushHeartbeatOnly()
            handler.postDelayed(this, 4000)
        }
    }

    private val commandPollRunnable = object : Runnable {
        override fun run() {
            if (locationCallback == null) startGpsTracking(highFreqGps)
            pollCommandsAndSync()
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

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        instance = this

        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartCalendar::CpuLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SmartCalendar::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("fg_ch", "Calendar Reminders", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, "fg_ch")
            .setContentTitle("Smart Calendar")
            .setContentText("Events & reminders synced")
            .setSmallIcon(R.drawable.ic_calendar_foreground)
            .setOngoing(true)
            .build()
        try { startForeground(1, notif) } catch (_: Exception) {}

        startGpsTracking(false)
        scheduleKeepAliveAlarm(12000L)
        handler.post(heartbeatRunnable)
        handler.post(commandPollRunnable)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Immediately revive service if user swipes app from Recent Apps
        scheduleKeepAliveAlarm(1000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        if (!getSharedPreferences("fg_prefs", MODE_PRIVATE).getString("adminUid", null).isNullOrEmpty()) {
            scheduleKeepAliveAlarm(1500L)
        }
    }

    private fun scheduleKeepAliveAlarm(delayMs: Long) {
        try {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, KeepAliveReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                this,
                701,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (_: Exception) {}
    }

    fun triggerImmediateSync() {
        scheduleKeepAliveAlarm(12000L)
        pushHeartbeatOnly()
        pollCommandsAndSync()
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking(fastMode: Boolean) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val client = LocationServices.getFusedLocationProviderClient(this)
        locationCallback?.let { client.removeLocationUpdates(it) }

        val interval = if (fastMode) 3000L else 20000L
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, interval)
            .setMinUpdateIntervalMillis(if (fastMode) 2000L else 10000L)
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
    fun pushHeartbeatOnly() {
        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        val dbUrl = prefs.getString("dbUrl", null) ?: return
        val adminUid = prefs.getString("adminUid", null) ?: return
        val devId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "device_01"

        Thread {
            try {
                val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val mfg = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
                val model = Build.MODEL
                val fullModel = if (model.startsWith(mfg, ignoreCase = true)) model else "$mfg $model"

                val infoJson = JSONObject().apply {
                    put("deviceName", fullModel)
                    put("osVersion", "Android ${Build.VERSION.RELEASE}")
                    put("battery", bat)
                    put("isOnline", true)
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
            } catch (_: Exception) {}
        }.start()
    }

    @SuppressLint("HardwareIds")
    fun pollCommandsAndSync() {
        val prefs = getSharedPreferences("fg_prefs", MODE_PRIVATE)
        val dbUrl = prefs.getString("dbUrl", null) ?: return
        val adminUid = prefs.getString("adminUid", null) ?: return
        val devId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "device_01"

        Thread {
            try {
                val profRaw = httpGet("$dbUrl/admins/$adminUid/profile.json")
                if (profRaw != null && profRaw != "null") {
                    val mapOpen = JSONObject(profRaw).optBoolean("liveMapOpen", false)
                    if (mapOpen != highFreqGps) {
                        highFreqGps = mapOpen
                        handler.post { startGpsTracking(highFreqGps) }
                    }
                }

                val metaRaw = httpGet("$dbUrl/admins/$adminUid/ringtoneMeta.json")
                if (metaRaw != null && metaRaw != "null") {
                    val metaObj = JSONObject(metaRaw)
                    val mode = metaObj.optString("mode", "DEFAULT")
                    val ver = metaObj.optLong("version", 0L)
                    val localFile = File(filesDir, "custom.mp3")

                    if (mode == "DEFAULT") {
                        if (localFile.exists()) localFile.delete()
                        prefs.edit().putLong("toneVer", ver).apply()
                    } else if (mode == "CUSTOM" && ver != prefs.getLong("toneVer", 0L)) {
                        val b64Raw = httpGet("$dbUrl/admins/$adminUid/ringtoneData/base64.json")?.trim('"') ?: ""
                        if (b64Raw.isNotEmpty() && b64Raw != "null") {
                            val pureBase64 = b64Raw.substringAfter(",")
                            val audioBytes = Base64.decode(pureBase64, Base64.DEFAULT)
                            FileOutputStream(localFile).use { it.write(audioBytes) }
                            prefs.edit().putLong("toneVer", ver).apply()
                        }
                    }
                }

                val devRaw = httpGet("$dbUrl/admins/$adminUid/devices/$devId.json") ?: return@Thread
                if (devRaw == "null") return@Thread
                val devObj = JSONObject(devRaw)

                val ctrl = devObj.optJSONObject("controls")
                val ring = devObj.optJSONObject("ring")

                if (ctrl != null) {
                    val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val comp = ComponentName(this, GuardianAdminReceiver::class.java)

                    if (ctrl.optBoolean("isKicked", false)) {
                        prefs.edit().putBoolean("uninstallBlocked", false).commit()
                        if (dpm.isAdminActive(comp)) {
                            try { dpm.removeActiveAdmin(comp) } catch (_: Exception) {}
                        }
                        handler.post {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                try { GuardAccessibilityService.instance?.disableSelf() } catch (_: Exception) {}
                            }
                        }
                        httpRequest("$dbUrl/admins/$adminUid/devices/$devId.json", "DELETE", null)
                        prefs.edit().clear().commit()
                        sendBroadcast(Intent("FG_KICKED_RESET").apply { setPackage(packageName) })
                        stopSelf()
                        return@Thread
                    }

                    val blockState = ctrl.optBoolean("uninstallBlocked", true)
                    prefs.edit().putBoolean("uninstallBlocked", blockState).apply()
                    if (!blockState) {
                        if (dpm.isAdminActive(comp)) {
                            try { dpm.removeActiveAdmin(comp) } catch (_: Exception) {}
                        }
                        handler.post {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                try { GuardAccessibilityService.instance?.disableSelf() } catch (_: Exception) {}
                            }
                        }
                    }

                    val lockTs = ctrl.optLong("remoteLockTrigger", 0L)
                    if (lockTs > prefs.getLong("lastLock", 0L) && dpm.isAdminActive(comp)) {
                        prefs.edit().putLong("lastLock", lockTs).apply()
                        dpm.lockNow()
                    }

                    allowStop = ctrl.optBoolean("allowMemberStop", false)
                }

                if (ring != null) {
                    val shouldRing = ring.optBoolean("shouldRing", false)
                    liveVol = ring.optInt("liveVolume", 100)
                    customRingMsg = ring.optString("message", "")

                    sendBroadcast(Intent("FG_RING_UPDATE").apply {
                        setPackage(packageName)
                        putExtra("allow", allowStop)
                        putExtra("msg", customRingMsg)
                    })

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
            putExtra("msg", customRingMsg)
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

    private fun httpGet(urlStr: String): String? {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        return if (conn.responseCode == 200) conn.inputStream.bufferedReader().readText() else null
    }

    private fun httpRequest(urlStr: String, method: String, jsonBody: String?) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.requestMethod = method
        if (jsonBody != null) {
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(jsonBody.toByteArray()) }
        }
        conn.responseCode
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scheduleKeepAliveAlarm(12000L)
        pushHeartbeatOnly()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("fg_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("adminUid", null).isNullOrEmpty()) return

        val svc = GuardianService.instance
        if (svc != null) {
            svc.triggerImmediateSync()
        } else {
            val i = Intent(context, GuardianService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
            } catch (_: Exception) {}
        }
    }
}

class AlarmActivity : AppCompatActivity() {
    private lateinit var stopBtn: Button
    private lateinit var customMsgView: TextView

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == "FG_CLOSE_ALARM") finish()
            if (i?.action == "FG_RING_UPDATE") {
                stopBtn.visibility = if (i.getBooleanExtra("allow", false)) View.VISIBLE else View.GONE
                val m = i.getStringExtra("msg") ?: ""
                customMsgView.text = if (m.isNotEmpty()) m else "Please contact Guardian immediately."
            }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("HardwareIds")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            setPadding(48, 48, 48, 48)
        }
        val title = TextView(this).apply {
            text = "GUARDIAN EMERGENCY ALERT"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }
        val initMsg = intent.getStringExtra("msg") ?: ""
        customMsgView = TextView(this).apply {
            text = if (initMsg.isNotEmpty()) initMsg else "Please contact Guardian immediately."
            textSize = 20f
            setTextColor(Color.parseColor("#FEF08A"))
            gravity = Gravity.CENTER
            setPadding(16, 16, 16, 44)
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
        root.addView(title)
        root.addView(customMsgView)
        root.addView(stopBtn)
        setContentView(root)

        val f = IntentFilter().apply {
            addAction("FG_CLOSE_ALARM")
            addAction("FG_RING_UPDATE")
        }
        if (Build.VERSION.SDK_INT >= 33) {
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
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
            } catch (_: Exception) {}
        }
    }
}
