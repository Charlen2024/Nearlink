package com.charlen2024.nearlink

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Typeface
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import android.animation.ValueAnimator
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.setPadding
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.navigationrail.NavigationRailView
import com.google.android.material.textfield.TextInputEditText
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.DatagramPacket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.security.SecureRandom
import android.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import java.security.cert.X509Certificate

private data class Desktop(val url: String, val code: String, val name: String, val session: String, val deviceId: String = "", val fingerprint: String = "")
private data class NearbyPhone(val id: String, val name: String, val address: String, val port: Int, val lastSeen: Long, val routeGeneration: Long, val transferVersion: Int = 1, val fingerprint: String = "")
private data class NearbyDesktop(val id: String, val name: String, val url: String, val lastSeen: Long, val routeGeneration: Long, val fingerprint: String = "")
private data class RadarDevice(val id: String, val name: String, val isPhone: Boolean, val paired: Boolean, val pending: Boolean)
private data class DesktopOutgoingTransfer(val id: String, val reusedJournal: Boolean)

private class PhoneFileTransfer(
    val id: String,
    val peer: NearbyPhone,
    val uri: Uri,
    val name: String,
    val contentType: String,
    val size: Long
) {
    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    val runGate = TransferRunGate()
    @Volatile var completedBytes: Long = 0
    @Volatile var receiverStateObserved: Boolean = false
    @Volatile var status: String = "正在准备"
    @Volatile var activeSocket: Socket? = null
    @Volatile var statusView: TextView? = null
    @Volatile var progressView: ProgressBar? = null
    @Volatile var actionView: MaterialButton? = null
}

class PortraitCaptureActivity : CaptureActivity()

class MainActivity : AppCompatActivity() {
    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val phoneTlsIdentity by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { PhoneTlsIdentity(phoneId) }

    /** Route LAN traffic through the current Wi-Fi even when another network is the OS default. */
    private fun lanHttpClient(
        readTimeoutSeconds: Long? = null,
        network: android.net.Network? = activeWifiNetwork,
        pinnedFingerprint: String? = null
    ): OkHttpClient = http.newBuilder().apply {
        network?.let { socketFactory(it.socketFactory) }
        readTimeoutSeconds?.let { readTimeout(it, TimeUnit.SECONDS) }
        if (!pinnedFingerprint.isNullOrBlank()) {
            val trustManager = phoneTlsIdentity.pinnedTrustManager(pinnedFingerprint)
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), SecureRandom()) }
            sslSocketFactory(context.socketFactory, trustManager)
            hostnameVerifier { _, session ->
                val certificate = session.peerCertificates.firstOrNull() as? X509Certificate
                certificate != null && phoneTlsIdentity.fingerprintMatches(certificate, pinnedFingerprint)
            }
        }
    }.build()
    private val activeDesktopTransferCalls = ConcurrentHashMap.newKeySet<Call>()
    private fun executeDesktopTransferRequest(request: Request, network: android.net.Network?, pinnedFingerprint: String? = null): Response {
        val routeSnapshot = LanRouteSnapshot(network, discoveryNetworkGeneration)
        val path = request.url.encodedPath
        val responseTimeoutSeconds = when {
            path.endsWith("/chunk") -> {
                val chunkSize = request.body?.contentLength()?.coerceAtLeast(0L) ?: (4L * 1024 * 1024)
                (30L + (chunkSize / (64L * 1024L)) * 4L).coerceIn(45L, TimeUnit.MINUTES.toSeconds(8))
            }
            path.endsWith("/complete") -> {
                val fileSize = request.url.queryParameter("size")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                (TimeUnit.MINUTES.toSeconds(10) + (fileSize / (1024L * 1024L)) * 2L)
                    .coerceAtMost(TimeUnit.HOURS.toSeconds(1))
            }
            else -> 45L
        }
        // A 4 MiB chunk may take far longer than OkHttp's 10 second default on a
        // congested LAN. The server commits each chunk durably before replying,
        // so use a matching response budget as well. Route-change handling still
        // cancels active calls immediately and resumes from the acknowledged offset.
        val pin = pinnedFingerprint ?: devices.firstOrNull { device -> runCatching { URI(device.url).host == request.url.host }.getOrDefault(false) }?.fingerprint
        if (!request.url.isHttps || pin.isNullOrBlank() || pin.length != 64 || !pin.all { it.digitToIntOrNull(16) != null })
            throw java.io.IOException("传输已停止：设备没有经过配对确认的 HTTPS 身份，请重新配对")
        val call = lanHttpClient(responseTimeoutSeconds, network, pin).newBuilder()
            .writeTimeout(8, TimeUnit.MINUTES)
            .build()
            .newCall(request)
        activeDesktopTransferCalls.add(call)
        // A network callback can run after awaitWifiNetworkForTransfer() returns
        // but before this call is registered. In that ordering, the callback's
        // cancellation sweep misses the new call; reject it if it belongs to an
        // older route generation or a Wi-Fi Network that is no longer active.
        if (!routeSnapshot.isCurrent(activeWifiNetwork, discoveryNetworkGeneration)) call.cancel()
        try { return call.execute() }
        finally { activeDesktopTransferCalls.remove(call) }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val wifiNetworkStateLock = java.util.concurrent.locks.ReentrantLock()
    private val wifiNetworkChanged = wifiNetworkStateLock.newCondition()
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private val histories = ConcurrentHashMap<String, MutableList<JSONObject>>()
    private val devices = mutableListOf<Desktop>()
    private val nearbyPhones = ConcurrentHashMap<String, NearbyPhone>()
    private val nearbyDesktops = ConcurrentHashMap<String, NearbyDesktop>()
    private val pairingDesktopIds = ConcurrentHashMap.newKeySet<String>()
    private val pairingPhoneIds = ConcurrentHashMap.newKeySet<String>()
    private val phoneHistories = ConcurrentHashMap<String, MutableList<JSONObject>>()
    private var selectedPhoneId: String? = null
    private var deviceEditMode = false
    private val selectedPairedComputerIds = mutableSetOf<String>()
    private val selectedPairedPhoneIds = mutableSetOf<String>()
    @Volatile private var phoneServer: ServerSocket? = null
    private var phoneServerThread: Thread? = null
    private val activePhoneServerClients = ConcurrentHashMap.newKeySet<Socket>()
    private val activePhoneOutboundSockets = ConcurrentHashMap.newKeySet<Socket>()
    private var phoneId: String = ""
    // Bound concurrent socket work so simultaneous large transfers cannot create
    // an unbounded number of threads on memory-constrained Android devices.
    private val phoneTransferExecutor = java.util.concurrent.ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(32),
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val socketDeadlineExecutor = java.util.concurrent.ScheduledThreadPoolExecutor(
        1, java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, "NearlinkSocketDeadline").apply { isDaemon = true }
        }
    ).apply {
        // Every request schedules a deadline; remove cancelled deadlines now so
        // sustained traffic cannot accumulate expired timer entries in memory.
        setRemoveOnCancelPolicy(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        setContinueExistingPeriodicTasksAfterShutdownPolicy(false)
    }
    // Keep accepted LAN requests responsive even when outgoing transfers occupy
    // their own workers while waiting for another device or a network route.
    private val phoneServerExecutor = java.util.concurrent.ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(32),
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val phoneTransferJournalLock = Any()
    private val desktopTransferJournalLock = Any()
    private val phoneHistoryPersistenceLock = Any()
    private val phoneUploadLocks = Array(64) { Any() }
    private val desktopUploadLocks = Array(64) { Any() }
    private val phoneTransferStore by lazy {
        PhoneTransferStore(File(filesDir, "phone-transfers"), ::removeInvalidPhoneFileHistory)
    }
    private val phoneSocketTransferProtocol by lazy {
        PhoneSocketTransferProtocol(phoneTransferStore) { transfer, completed, senderName ->
            val item = JSONObject().put("id", transfer.id).put("kind", "file").put("from", senderName)
                .put("fromId", transfer.senderId).put("name", transfer.name).put("contentType", transfer.contentType)
                .put("size", transfer.size).put("path", completed.path).put("time", transfer.time).put("outgoing", false)
            appendPhoneHistory(transfer.senderId, item, durable = true)
            main { if (page == "连接" || (page == "传输" && selectedPhoneId == transfer.senderId)) render() }
        }
    }
    private val activePhoneTransfers = ConcurrentHashMap<String, PhoneFileTransfer>()
    private val pendingPhoneApprovals = ConcurrentHashMap<String, CountDownLatch>()
    private var selected = 0
    private var page = "连接"
    private var root: LinearLayout? = null
    private var content: LinearLayout? = null
    private var homeHeader: View? = null
    private var navRail: NavigationRailView? = null
    private var navCollapseButton: TextView? = null
    private var navCollapsed = false
    private val connectDestinationId = View.generateViewId()
    private val devicesDestinationId = View.generateViewId()
    private val transferDestinationId = View.generateViewId()
    private val settingsDestinationId = View.generateViewId()
    private val aboutDestinationId = View.generateViewId()
    private var statusText: TextView? = null
    private var pendingDownload: JSONObject? = null
    private var pendingAnnotatedBitmap: Bitmap? = null
    private var externalUris: List<Uri> = emptyList()
    private val messageNotificationPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    @Volatile private var destroyed = false
    @Volatile private var updateCheckInProgress = false
    private val updateCheckIntervalMs = 15 * 60 * 1000L
    private val updateCheckRunnable = object : Runnable {
        override fun run() {
            if (!destroyed && page != "传输") checkForAndroidUpdate(manual = false)
            if (!destroyed) handler.postDelayed(this, updateCheckIntervalMs)
        }
    }
    private var discoveryThread: Thread? = null
    @Volatile private var discoveryNetworkGeneration = 0L
    @Volatile private var activeDiscoverySockets: List<MulticastSocket> = emptyList()
    @Volatile private var activeWifiNetwork: android.net.Network? = null
    private var discoveryNetworkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var nearbyScanning = true
    private val nearbyScanDurationMs = 12_000L
    private val stopNearbyScanRunnable = Runnable {
        nearbyScanning = false
        if (page == "连接") render()
    }
    private var multicastLock: WifiManager.MulticastLock? = null
    private val darkMode get() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val pageBackground get() = if (darkMode) 0xff11151b.toInt() else 0xfff7f8fa.toInt()
    private val cardBackground get() = if (darkMode) 0xff1b222b.toInt() else Color.WHITE
    private val primaryText get() = if (darkMode) 0xfff1f4f8.toInt() else 0xff1f2937.toInt()
    private val secondaryText get() = if (darkMode) 0xffaab5c3.toInt() else 0xff6f7a8b.toInt()
    private val outline get() = if (darkMode) 0xff343e4a.toInt() else 0xffe7ebf0.toInt()
    private val subtleFill get() = if (darkMode) 0xff252e39.toInt() else 0xffe9edf2.toInt()

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) addDesktopFromLink(result.contents)
    }
    private val uploadPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris?.forEach { if (selectedPhoneId != null) uploadToPhone(it) else upload(it) }
    }
    private val savePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val item = pendingDownload
        if (uri != null && item != null) download(item, uri)
        pendingDownload = null
    }
    private val annotatedImagePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bitmap = pendingAnnotatedBitmap
        pendingAnnotatedBitmap = null
        if (uri != null && bitmap != null) try {
            contentResolver.openOutputStream(uri)?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            toast("标注图片已保存")
        } catch (e: Exception) { toast("保存失败：${e.message}") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = savedInstanceState?.getString("page") ?: "连接"
        val themeMode = when (getSharedPreferences("nearlink", MODE_PRIVATE).getString("theme", "system")) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(themeMode)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply { isAppearanceLightStatusBars = !darkMode; isAppearanceLightNavigationBars = !darkMode }
        loadDevices()
        phoneId = getSharedPreferences("nearlink", MODE_PRIVATE).getString("phoneDeviceId", null)
            ?: UUID.randomUUID().toString().also { getSharedPreferences("nearlink", MODE_PRIVATE).edit().putString("phoneDeviceId", it).apply() }
        loadPhoneHistories()
        startPhoneServer()
        startDiscovery()
        buildShell()
        beginNearbySearch(clearResults = false, refreshUi = false)
        createMessageNotificationChannel()
        connectAll()
        handleExternalFileIntent(intent)
        handleMessageNotificationIntent(intent)
        requestMessageNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalFileIntent(intent)
        handleMessageNotificationIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val lastCheck = getSharedPreferences("nearlink", MODE_PRIVATE).getLong("lastUpdateCheck", 0L)
        if (page != "传输" && System.currentTimeMillis() - lastCheck > updateCheckIntervalMs)
            checkForAndroidUpdate(manual = false)
        handler.removeCallbacks(updateCheckRunnable)
        handler.postDelayed(updateCheckRunnable, updateCheckIntervalMs)
    }

    override fun onPause() {
        handler.removeCallbacks(updateCheckRunnable)
        super.onPause()
    }

    private fun checkForAndroidUpdate(manual: Boolean) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            if (manual) toast("本地调试版本不参与正式版更新检测")
            return
        }
        if (updateCheckInProgress) return
        updateCheckInProgress = true
        executePhoneTask(onRejected = {
            updateCheckInProgress = false
            if (manual) toast("后台任务繁忙，暂时无法检查更新")
        }) {
            try {
                val request = Request.Builder().url("https://62.234.27.86/api/v1/releases/android").get().build()
                val release = http.newBuilder().readTimeout(12, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("更新服务暂不可用（${response.code}）")
                    JSONObject(response.body?.string().orEmpty())
                }
                getSharedPreferences("nearlink", MODE_PRIVATE).edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply()
                val latestName = release.optString("version", "").removePrefix("v")
                val latestCode = release.optLong("versionCode", 0L)
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                val currentName = packageInfo.versionName ?: "1.0.0"
                val currentCode = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
                val hasUpdate = latestName.isNotBlank() && latestCode > currentCode
                val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
                if (hasUpdate && !manual && prefs.getString("dismissedAndroidUpdateVersion", "") == latestName) return@executePhoneTask
                main {
                    if (hasUpdate) showAndroidUpdateDialog(release, latestName, currentName, currentCode)
                    else if (manual) AlertDialog.Builder(this).setTitle("已是最新版本")
                        .setMessage("Nearlink $currentName 已是最新版本。")
                        .setPositiveButton("确定", null).show()
                }
            } catch (error: Exception) {
                if (manual) main { toast("检查更新失败：${error.message ?: "网络暂不可用"}") }
            } finally { updateCheckInProgress = false }
        }
    }

    private fun showAndroidUpdateDialog(release: JSONObject, latestName: String, currentName: String, currentCode: Long) {
        if (isFinishing || isDestroyed) return
        val notes = release.optString("notes").takeUnless { it == "Nearlink $latestName 已发布。" }.orEmpty()
        val message = buildString {
            if (notes.isNotBlank()) appendLine(notes)
            append("当前版本：$currentName（${currentCode}）\n最新版本：$latestName（${release.optLong("versionCode")}）\n现在下载并安装更新吗？")
        }
        AlertDialog.Builder(this)
            .setTitle("Nearlink 有新版本 ${release.optString("version")}")
            .setMessage(message)
            .setNegativeButton("稍后") { _, _ ->
                getSharedPreferences("nearlink", MODE_PRIVATE).edit()
                    .putString("dismissedAndroidUpdateVersion", latestName).apply()
            }
            .setPositiveButton("下载并更新") { _, _ -> downloadAndroidUpdate(release) }
            .show()
    }

    private fun downloadAndroidUpdate(release: JSONObject) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("需要允许安装更新")
                .setMessage("请允许 Nearlink 安装应用。返回后再次点击“检查更新”即可继续。")
                .setNegativeButton("取消", null)
                .setPositiveButton("打开设置") { _, _ ->
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }.show()
            return
        }
        val url = release.optString("downloadUrl")
        val uri = try { Uri.parse("https://62.234.27.86").buildUpon().encodedPath(url).build() } catch (_: Exception) { null }
        if (uri == null || uri.scheme != "https" || uri.host != "62.234.27.86") { toast("更新下载地址无效"); return }
        toast("正在下载 Nearlink 更新…")
        executePhoneTask {
            try {
                val request = Request.Builder().url(uri.toString()).get().build()
                val apk = File(cacheDir, "updates/Nearlink-Android.apk")
                apk.parentFile?.mkdirs()
                http.newBuilder().readTimeout(5, TimeUnit.MINUTES).build().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("下载失败（${response.code}）")
                    val body = response.body ?: throw java.io.IOException("更新文件为空")
                    body.byteStream().use { input -> apk.outputStream().use { input.copyTo(it) } }
                }
                val expected = release.optString("sha256").lowercase()
                val actual = java.security.MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
                if (expected.isBlank() || !java.security.MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray()))
                    throw java.io.IOException("更新文件校验失败")
                main {
                    val contentUri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.updates", apk)
                    val install = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(contentUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(install)
                }
            } catch (error: Exception) { main { toast("更新下载失败：${error.message ?: "请稍后重试"}") } }
        }
    }

    private fun requestMessageNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            messageNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun createMessageNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("nearlink_messages_v2", "新消息提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Nearlink 收到新消息时播放提示音并振动"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
                setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun notifyReceivedMessage(sender: String, text: String, messageId: String, phonePeerId: String? = null, desktopUrl: String? = null) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.parse("nearlink://message/${Uri.encode(messageId)}")
            putExtra("nearlinkMessageNotification", true)
            phonePeerId?.let { putExtra("nearlinkPhonePeerId", it) }
            desktopUrl?.let { putExtra("nearlinkDesktopUrl", it) }
        }
        val requestCode = messageId.hashCode()
        val pending = PendingIntent.getActivity(this, requestCode, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "nearlink_messages_v2")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Nearlink · $sender")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try { NotificationManagerCompat.from(this).notify("nearlink-message:$messageId", 0, notification) } catch (_: SecurityException) { }
    }

    private fun handleMessageNotificationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("nearlinkMessageNotification", false) != true) return
        val peerId = intent.getStringExtra("nearlinkPhonePeerId")
        val desktopUrl = intent.getStringExtra("nearlinkDesktopUrl")
        if (!peerId.isNullOrBlank()) {
            selectedPhoneId = peerId
        } else if (!desktopUrl.isNullOrBlank()) {
            val index = devices.indexOfFirst { it.url == desktopUrl }
            if (index >= 0) { selected = index; selectedPhoneId = null }
        }
        page = "传输"
        if (content != null) render()
        intent.removeExtra("nearlinkMessageNotification")
    }

    private fun handleExternalFileIntent(intent: Intent?) {
        if (intent == null) return
        val incoming = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let(incoming::add)
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(incoming::add)
                if (incoming.isEmpty()) intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(incoming::add) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let(incoming::addAll)
                if (incoming.isEmpty()) intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(incoming::add) }
            }
        }
        val files = incoming.distinct()
        if (files.isEmpty()) return
        externalUris = files
        selectedPhoneId = null
        page = "连接"
        if (content != null) render()
    }

    private fun sendExternalFilesToDesktop(index: Int) {
        if (externalUris.isEmpty()) return
        selectedPhoneId = null
        selected = index
        val files = externalUris
        externalUris = emptyList()
        page = "传输"
        render()
        files.forEach { upload(it) }
    }

    private fun sendExternalFilesToPhone(peer: NearbyPhone) {
        if (externalUris.isEmpty()) return
        selectedPhoneId = peer.id
        val files = externalUris
        externalUris = emptyList()
        page = "传输"
        render()
        files.forEach { uploadToPhone(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacks(updateCheckRunnable)
        handler.removeCallbacks(stopNearbyScanRunnable)
        discoveryThread?.interrupt()
        discoveryNetworkCallback?.let { callback ->
            try { (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(callback) } catch (_: Exception) { }
        }
        activeDiscoverySockets.forEach { try { it.close() } catch (_: Exception) { } }
        phoneServerThread?.interrupt()
        try { phoneServer?.close() } catch (_: Exception) { }
        activeDesktopTransferCalls.forEach { try { it.cancel() } catch (_: Exception) { } }
        activePhoneTransfers.values.forEach { try { it.activeSocket?.close() } catch (_: Exception) { } }
        activePhoneServerClients.forEach { try { it.close() } catch (_: Exception) { } }
        activePhoneOutboundSockets.forEach { try { it.close() } catch (_: Exception) { } }
        phoneTransferExecutor.shutdownNow()
        phoneServerExecutor.shutdownNow()
        socketDeadlineExecutor.shutdownNow()
        multicastLock?.let { if (it.isHeld) it.release() }
        sockets.values.forEach { it.close(1000, "app closed") }
        sockets.clear()
        super.onDestroy()
    }

    private fun buildShell() {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(pageBackground) }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(0, bars.top, 0, maxOf(bars.bottom, ime.bottom))
            insets
        }
        root = outer
        val rail = NavigationRailView(this).apply {
            setBackgroundColor(cardBackground)
            labelVisibilityMode = NavigationBarView.LABEL_VISIBILITY_LABELED
            val activeColors = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(if (darkMode) 0xffa9c7ff.toInt() else 0xff245fb8.toInt(), secondaryText)
            )
            itemIconTintList = activeColors
            itemTextColor = activeColors
            setItemActiveIndicatorColor(android.content.res.ColorStateList.valueOf(if (darkMode) 0xff283b5c.toInt() else 0xffe8f0fe.toInt()))
            menu.add(0, connectDestinationId, 0, "连接").setIcon(R.drawable.ic_connect).isCheckable = true
            menu.add(0, devicesDestinationId, 1, "设备").setIcon(R.drawable.ic_devices).isCheckable = true
            menu.add(0, transferDestinationId, 2, "传输").setIcon(R.drawable.ic_transfer).isCheckable = true
            menu.add(0, settingsDestinationId, 3, "设置").setIcon(R.drawable.ic_settings).isCheckable = true
            menu.add(0, aboutDestinationId, 4, "关于").setIcon(R.drawable.ic_info).isCheckable = true
            setOnItemSelectedListener { item ->
                val nextPage = when (item.itemId) {
                    connectDestinationId -> "连接"
                    devicesDestinationId -> "设备"
                    transferDestinationId -> "传输"
                    settingsDestinationId -> "设置"
                    else -> "关于"
                }
                if (page != nextPage) {
                if (page == "设备" && nextPage != "设备") {
                    deviceEditMode = false
                    selectedPairedComputerIds.clear()
                    selectedPairedPhoneIds.clear()
                }
                    page = nextPage
                    if (nextPage == "连接") beginNearbySearch(clearResults = true, refreshUi = false)
                    render()
                }
                true
            }
        }
        navRail = rail
        val collapse = TextView(this).apply {
            text = "‹"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(secondaryText)
            contentDescription = "收起侧边栏"
            setOnClickListener { toggleNavigationRail() }
        }
        navCollapseButton = collapse
        collapse.layoutParams = LinearLayout.LayoutParams(-1, dp(52))
        rail.addHeaderView(collapse)
        outer.addView(rail, LinearLayout.LayoutParams(dp(80), -1))
        val mainPane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(mainPane, LinearLayout.LayoutParams(0, -1, 1f))
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(16), dp(8)) }
        top.addView(label("Nearlink", 22, primaryText, true))
        top.addView(label("手机与 Windows 之间的局域网互传", 12, secondaryText).apply { setPadding(0, dp(2), 0, dp(4)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        statusText = label("正在连接设备…", 13, secondaryText)
        top.addView(statusText)
        homeHeader = top
        mainPane.addView(top)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        mainPane.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(outer)
        render()
    }

    private fun render() {
        val host = content ?: return
        val widthDp = resources.configuration.screenWidthDp
        val availableWidth = widthDp - if (navCollapsed) 64 else 80
        val sideInsetDp = if (availableWidth >= 1200) ((availableWidth - 1040) / 2).coerceAtLeast(12) else 12
        host.setPadding(dp(sideInsetDp), dp(4), dp(sideInsetDp), dp(8))
        homeHeader?.visibility = if (page == "连接") View.VISIBLE else View.GONE
        val destinationId = when (page) {
            "连接" -> connectDestinationId
            "设备" -> devicesDestinationId
            "传输" -> transferDestinationId
            "设置" -> settingsDestinationId
            else -> aboutDestinationId
        }
        navRail?.menu?.findItem(destinationId)?.isChecked = true
        host.removeAllViews()
        when (page) {
            "连接" -> renderDevices(host)
            "设备" -> renderPairedDevices(host)
            "传输" -> renderTransfer(host)
            "设置" -> renderSettings(host)
            else -> renderAbout(host)
        }
    }

    private fun toggleNavigationRail() {
        val rail = navRail ?: return
        navCollapsed = !navCollapsed
        val targetWidth = dp(if (navCollapsed) 64 else 80)
        val startWidth = rail.layoutParams.width
        rail.labelVisibilityMode = if (navCollapsed) NavigationBarView.LABEL_VISIBILITY_UNLABELED else NavigationBarView.LABEL_VISIBILITY_LABELED
        navCollapseButton?.apply {
            contentDescription = if (navCollapsed) "展开侧边栏" else "收起侧边栏"
            animate().rotation(if (navCollapsed) 180f else 0f).setDuration(180).start()
        }
        ValueAnimator.ofInt(startWidth, targetWidth).apply {
            duration = 180
            addUpdateListener { animator ->
                rail.layoutParams = rail.layoutParams.apply { width = animator.animatedValue as Int }
            }
            start()
        }
    }

    private fun renderSettings(host: LinearLayout) {
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val pageContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(pageContent)
        host.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        sectionHeader(pageContent, "设置", "管理 Nearlink 的外观与使用方式")
        val identityCard = card()
        identityCard.addView(label("设备标识", 17, primaryText, true))
        identityCard.addView(label("连接的电脑和其他手机会用这个名称识别你。", 13, secondaryText).apply { setPadding(0, dp(4), 0, dp(10)) })
        val identityInput = com.google.android.material.textfield.TextInputEditText(this).apply {
            setText(currentDeviceName())
            hint = "例如：我的手机"
            setSingleLine(true)
            maxLines = 1
            filters = arrayOf(android.text.InputFilter.LengthFilter(32))
        }
        identityCard.addView(identityInput, marginBottom(8))
        val identityStatus = label("", 12, secondaryText)
        val saveIdentity = MaterialButton(this).apply {
            text = "保存设备标识"
            isAllCaps = false
            setOnClickListener {
                val updatedName = identityInput.text?.toString()?.trim().orEmpty()
                if (updatedName.isBlank()) {
                    identityStatus.text = "请填写设备标识"
                } else {
                    getSharedPreferences("nearlink", MODE_PRIVATE).edit().putString("deviceName", updatedName.take(32)).apply()
                    val rename = JSONObject().put("type", "rename").put("name", currentDeviceName()).toString()
                    sockets.values.forEach { it.send(rename) }
                    identityStatus.text = "已保存，连接设备名称已更新"
                }
            }
        }
        identityCard.addView(saveIdentity)
        identityCard.addView(identityStatus.apply { setPadding(0, dp(6), 0, 0) })
        pageContent.addView(identityCard, marginBottom(12))
        val themeCard = card()
        themeCard.addView(label("外观", 17, primaryText, true))
        themeCard.addView(label("选择主题，也可以跟随系统设置。", 13, secondaryText).apply { setPadding(0, dp(4), 0, dp(10)) })
        val themeOptions = mutableMapOf<String, com.google.android.material.radiobutton.MaterialRadioButton>()
        val savedTheme = getSharedPreferences("nearlink", MODE_PRIVATE).getString("theme", "system") ?: "system"
        listOf(Triple("system", "跟随系统", "自动使用手机当前的浅色或深色主题"), Triple("light", "浅色", "使用浅色背景"), Triple("dark", "深色", "使用深色背景")).forEach { (key, title, description) ->
            val option = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(5), 0, dp(5)) }
            val radio = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
                text = title
                textSize = 15f
                isChecked = savedTheme == key
                setOnClickListener {
                    themeOptions.forEach { (optionKey, button) -> button.isChecked = optionKey == key }
                    setThemePreference(key)
                }
            }
            themeOptions[key] = radio
            option.addView(radio)
            option.addView(label(description, 12, secondaryText).apply { setPadding(dp(36), 0, 0, 0) })
            themeCard.addView(option)
        }
        pageContent.addView(themeCard, marginBottom(12))
    }

    private fun setThemePreference(theme: String) {
        getSharedPreferences("nearlink", MODE_PRIVATE).edit().putString("theme", theme).apply()
        val mode = when (theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    private fun renderAbout(host: LinearLayout) {
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val pageContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(pageContent)
        host.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        sectionHeader(pageContent, "关于 Nearlink", "手机与 Windows 之间的局域网互传")
        val about = card()
        about.addView(label("Nearlink", 22, primaryText, true))
        about.addView(label("在同一局域网内实时发送消息与文件。", 14, secondaryText).apply { setPadding(0, dp(8), 0, dp(16)) })
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0" } catch (_: Exception) { "1.0.0" }
        about.addView(label("版本 $version", 14, secondaryText).apply { setPadding(0, 0, 0, dp(10)) })
        about.addView(label("Designed by chao", 14, primaryText, true))
        about.addView(label("GitHub · charlen2024", 14, secondaryText).apply { setPadding(0, dp(5), 0, 0) })
        about.addView(MaterialButton(this).apply {
            text = "检查更新"; isAllCaps = false
            setOnClickListener { checkForAndroidUpdate(manual = true) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        pageContent.addView(about, marginBottom(12))
    }

    private fun renderDevices(host: LinearLayout) {
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val pageContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(pageContent)
        host.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        sectionHeader(pageContent, "附近设备", "同一局域网中的电脑和手机会显示在这里")
        if (externalUris.isNotEmpty()) {
            val pending = card()
            pending.addView(label("从其他应用打开了 ${externalUris.size} 个文件", 16, primaryText, true))
            pending.addView(label(externalUris.firstOrNull()?.let(::queryName) ?: "文件", 13, secondaryText).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(5), 0, 0) })
            pending.addView(label("点选下方任一在线设备即可发送", 13, if (darkMode) 0xff8ab4ff.toInt() else 0xff245fb8.toInt()).apply { setPadding(0, dp(8), 0, 0) })
            pageContent.addView(pending, marginBottom(12))
        }
        val discovered = nearbyDesktops.values.sortedBy { it.name.lowercase() }
        val peers = nearbyPhones.values.filter { it.id != phoneId }.sortedBy { it.name.lowercase() }
        val radarDevices = buildList {
            discovered.forEach { peer ->
                val paired = devices.any { it.deviceId == peer.id }
                add(RadarDevice(peer.id, peer.name, isPhone = false, paired = paired, pending = pairingDesktopIds.contains(peer.id)))
            }
            peers.forEach { peer ->
                add(RadarDevice(peer.id, peer.name, isPhone = true, paired = isPhoneTrusted(peer.id), pending = pairingPhoneIds.contains(peer.id)))
            }
        }
        val radar = card().apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(16), dp(12), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (darkMode) 0xff171d27.toInt() else 0xfff7f9fc.toInt())
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), outline)
            }
            val radarView = NearbyRadarView(this@MainActivity, darkMode, radarDevices) { target ->
                if (target.pending) return@NearbyRadarView
                if (target.isPhone) {
                    val peer = nearbyPhones[target.id] ?: return@NearbyRadarView
                    if (target.paired) {
                        if (externalUris.isNotEmpty()) sendExternalFilesToPhone(peer)
                        else { selectedPhoneId = peer.id; page = "传输"; render() }
                    } else requestPhonePair(peer)
                } else {
                    val peer = nearbyDesktops[target.id] ?: return@NearbyRadarView
                    val pairedIndex = devices.indexOfFirst { it.deviceId == peer.id }
                    if (pairedIndex >= 0) {
                        if (externalUris.isNotEmpty()) sendExternalFilesToDesktop(pairedIndex)
                        else { selectedPhoneId = null; selected = pairedIndex; page = "传输"; render() }
                    } else requestDesktopPair(peer)
                }
            }
            radarView.setScanning(nearbyScanning)
            addView(radarView, LinearLayout.LayoutParams(-1, dp(216)))
            val summary = when {
                nearbyScanning && radarDevices.isEmpty() -> "正在搜索附近设备…"
                nearbyScanning -> "找到 ${radarDevices.size} 台设备 · 点击设备继续"
                radarDevices.isEmpty() -> "本次没有发现设备"
                else -> "发现 ${radarDevices.size} 台设备 · 点击设备继续"
            }
            addView(label(summary, 15, primaryText, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(3)) })
            addView(label("点击已配对设备打开传输，或向新设备申请配对", 12, secondaryText).apply { gravity = Gravity.CENTER })
        }
        pageContent.addView(radar, marginBottom(14))
        if (radarDevices.isEmpty()) {
            pageContent.addView(label("请确认设备已打开 Nearlink，并连接同一 Wi-Fi。", 13, secondaryText).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(0), dp(12), dp(14))
            })
        }
        if (!nearbyScanning) pageContent.addView(MaterialButton(this).apply {
            text = "重新搜索附近设备"; isAllCaps = false
            setOnClickListener { beginNearbySearch(clearResults = true) }
        }, marginBottom(12))
        pageContent.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "手动添加（扫码连接）"; isAllCaps = false
            setOnClickListener {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("扫描电脑上 Nearlink 连接页中的二维码")
                    .setBeepEnabled(false)
                    .setCaptureActivity(PortraitCaptureActivity::class.java)
                    .setOrientationLocked(true))
            }
        }, marginBottom(16))
    }

    private fun renderPairedDevices(host: LinearLayout) {
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val pageContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(pageContent)
        host.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        pageContent.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "‹  返回附近设备"; isAllCaps = false
            setOnClickListener {
                deviceEditMode = false
                selectedPairedComputerIds.clear()
                selectedPairedPhoneIds.clear()
                page = "连接"
                render()
            }
        }, marginBottom(8))
        val trustedPhoneIds = getSharedPreferences("nearlink", MODE_PRIVATE)
            .getStringSet("trustedPhoneIds", emptySet()).orEmpty().toList().sortedBy { trustedPhoneName(it).lowercase() }
        val titleRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(label("已配对设备", 21, primaryText, true), LinearLayout.LayoutParams(0, -2, 1f))
        titleRow.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = if (deviceEditMode) "完成" else "编辑"; isAllCaps = false
            setOnClickListener {
                deviceEditMode = !deviceEditMode
                selectedPairedComputerIds.clear()
                selectedPairedPhoneIds.clear()
                render()
            }
        })
        pageContent.addView(titleRow)
        pageContent.addView(label(
            if (deviceEditMode) "勾选要移除的设备，可一次选择多台。"
            else "管理手机和电脑的配对记录。",
            13, secondaryText
        ).apply { setPadding(0, 0, 0, dp(14)) })
        val bulkRemoveButton = MaterialButton(this).apply {
            text = "移除所选（0）"
            isAllCaps = false
            isEnabled = false
            setOnClickListener { confirmRemoveSelectedDevices() }
        }
        fun refreshBulkRemoveButton() {
            val selectedCount = selectedPairedComputerIds.size + selectedPairedPhoneIds.size
            bulkRemoveButton.text = "移除所选（$selectedCount）"
            bulkRemoveButton.isEnabled = selectedCount > 0
        }
        pageContent.addView(label("电脑（${devices.size}）", 17, primaryText, true).apply { setPadding(0, dp(6), 0, dp(8)) })
        if (devices.isEmpty()) pageContent.addView(label("还没有配对电脑。", 14, secondaryText).apply { setPadding(dp(4), 0, 0, dp(12)) })
        devices.toList().forEach { device ->
            val box = card()
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val selectionKey = computerSelectionKey(device)
            if (deviceEditMode) row.addView(CheckBox(this).apply {
                isChecked = selectionKey in selectedPairedComputerIds
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedPairedComputerIds.add(selectionKey) else selectedPairedComputerIds.remove(selectionKey)
                    refreshBulkRemoveButton()
                }
            })
            row.addView(label(if (sockets.containsKey(device.url)) "●" else "○", 18,
                if (sockets.containsKey(device.url)) 0xff46a874.toInt() else secondaryText).apply { setPadding(0, 0, dp(12), 0) })
            val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            names.addView(label(device.name, 16, primaryText, true))
            names.addView(label(if (sockets.containsKey(device.url)) "在线" else "当前离线", 13, secondaryText).apply { setPadding(0, dp(4), 0, 0) })
            row.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row)
            pageContent.addView(box, marginBottom(10))
        }
        pageContent.addView(label("手机（${trustedPhoneIds.size}）", 17, primaryText, true).apply { setPadding(0, dp(18), 0, dp(8)) })
        if (trustedPhoneIds.isEmpty()) pageContent.addView(label("还没有配对手机。", 14, secondaryText).apply { setPadding(dp(4), 0, 0, dp(12)) })
        trustedPhoneIds.forEach { id ->
            val peer = nearbyPhones[id]
            val name = peer?.name ?: trustedPhoneName(id)
            val box = card()
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            if (deviceEditMode) row.addView(CheckBox(this).apply {
                isChecked = id in selectedPairedPhoneIds
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedPairedPhoneIds.add(id) else selectedPairedPhoneIds.remove(id)
                    refreshBulkRemoveButton()
                }
            })
            row.addView(label(if (peer == null) "○" else "●", 18, if (peer == null) secondaryText else 0xff46a874.toInt()).apply { setPadding(0, 0, dp(12), 0) })
            val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            names.addView(label(name, 16, primaryText, true))
            names.addView(label(if (peer == null) "当前离线" else "在线", 13, secondaryText).apply { setPadding(0, dp(4), 0, 0) })
            row.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row)
            pageContent.addView(box, marginBottom(10))
        }
        if (deviceEditMode) {
            pageContent.addView(bulkRemoveButton, marginBottom(14))
            // Rendering can be triggered by status refreshes while edit mode is
            // active. Recompute from the retained selection so the button does
            // not reset to a disabled zero-count state after the view rebuilds.
            refreshBulkRemoveButton()
        }
    }

    private fun requestDesktopPair(peer: NearbyDesktop) {
        if (!pairingDesktopIds.add(peer.id)) return
        render()
        executePhoneTask(onRejected = {
            pairingDesktopIds.remove(peer.id)
            render()
            toast("后台任务繁忙，请稍后重新申请配对")
        }) {
            try {
                val localAddress = localWifiAddress() ?: throw java.io.IOException("无法获取手机 Wi-Fi 地址，请确认已连接局域网")
                val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
                val tokenKey = "peerToken:${peer.id}"
                val localToken = prefs.getString(tokenKey, null) ?: newPeerToken().also {
                    prefs.edit().putString(tokenKey, it).apply()
                }
                if (peer.fingerprint.length != 64) throw java.io.IOException("电脑没有有效的安全身份，请重新搜索设备")
                val body = JSONObject()
                    .put("deviceId", phoneId)
                    .put("name", currentDeviceName())
                    .put("token", localToken)
                    .put("baseUrl", "https://$localAddress:51463")
                    .put("fingerprint", phoneTlsIdentity.fingerprint)
                    .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder().url("${peer.url.trimEnd('/')}/api/pair/request").post(body).build()
                val paired = lanHttpClient(45, pinnedFingerprint = peer.fingerprint).newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException(when (response.code) {
                        403 -> "对方尚未接受配对请求"
                        429 -> "请求太频繁，请稍后再试"
                        else -> "配对请求失败（${response.code}）"
                    })
                    val result = JSONObject(response.body?.string().orEmpty())
                    val deviceId = result.optString("deviceId")
                    val token = result.optString("token")
                    if (deviceId != peer.id || token.isBlank()) throw java.io.IOException("电脑返回的配对信息无效")
                    Desktop(peer.url, token, result.optString("name", peer.name), phoneId, peer.id, peer.fingerprint)
                }
                main {
                    pairingDesktopIds.remove(peer.id)
                    val existing = devices.indexOfFirst { it.deviceId == peer.id }
                    if (existing >= 0) devices[existing] = paired else devices.add(paired)
                    selected = devices.indexOfFirst { it.deviceId == peer.id }.coerceAtLeast(0)
                    saveDevices()
                    selectedPhoneId = null
                    page = "传输"
                    connectOne(paired)
                    render()
                    toast("已配对 ${paired.name}")
                }
            } catch (error: Exception) {
                main { pairingDesktopIds.remove(peer.id); render(); toast(error.message ?: "配对失败") }
            }
        }
    }

    private fun requestPhonePair(peer: NearbyPhone) {
        if (!pairingPhoneIds.add(peer.id)) return
        render()
        executePhoneTask(onRejected = {
            pairingPhoneIds.remove(peer.id)
            render()
            toast("后台任务繁忙，请稍后重新申请配对")
        }) {
            try {
                val request = JSONObject().put("type", "pair").put("id", UUID.randomUUID().toString())
                    .put("fromId", phoneId).put("fromName", currentDeviceName()).put("toId", peer.id)
                    .put("pairKey", newPeerToken())
                sendPhonePacket(peer, request, null, null)
                val trusted = getSharedPreferences("nearlink", MODE_PRIVATE)
                    .getStringSet("trustedPhoneIds", emptySet()).orEmpty().toMutableSet()
                trusted.add(peer.id)
                getSharedPreferences("nearlink", MODE_PRIVATE).edit().putStringSet("trustedPhoneIds", trusted).apply()
                saveTrustedPhoneFingerprint(peer.id, peer.fingerprint)
                saveTrustedPhonePairKey(peer.id, request.getString("pairKey"))
                saveTrustedPhoneName(peer.id, peer.name)
                main {
                    pairingPhoneIds.remove(peer.id)
                    selectedPhoneId = peer.id
                    page = "传输"
                    render()
                    toast("已与 ${peer.name} 配对")
                }
            } catch (error: Exception) {
                main { pairingPhoneIds.remove(peer.id); render(); toast(error.message ?: "配对请求失败") }
            }
        }
    }

    private fun isPhoneTrusted(id: String): Boolean = getSharedPreferences("nearlink", MODE_PRIVATE)
        .getStringSet("trustedPhoneIds", emptySet()).orEmpty().contains(id) &&
        !trustedPhoneFingerprint(id).isNullOrBlank() && !trustedPhonePairKey(id).isNullOrBlank()

    private fun localWifiAddress(): String? {
        val address = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo.ipAddress
        if (address == 0) return null
        return (0..3).joinToString(".") { shift -> ((address shr (shift * 8)) and 0xff).toString() }
    }

    private fun newPeerToken(): String = Base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun renderTransfer(host: LinearLayout) {
        selectedPhoneId?.let { id ->
            val peer = nearbyPhones[id]
            if (peer != null) renderPhoneTransfer(host, peer) else {
                val back = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text = "‹  附近手机"; isAllCaps = false; setOnClickListener { selectedPhoneId = null; page = "连接"; render() } }
                host.addView(back, marginBottom(8))
                val offline = card(); offline.addView(label("手机暂时离线", 18, primaryText, true)); offline.addView(label("对方重新打开 Nearlink 并连接到同一局域网后，就可以继续传输。", 14, secondaryText).apply { setPadding(0, dp(8), 0, 0) }); host.addView(offline)
            }
            return
        }
        if (devices.isEmpty()) { renderDevices(host); return }
        val current = devices.getOrNull(selected) ?: devices.first()
        val switch = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, devices.map { it.name + if (sockets.containsKey(it.url)) " · 在线" else "" })
            setSelection(selected.coerceIn(devices.indices))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { if (selected != position) { selected = position; render() } }
            }
        }
        host.addView(switch, marginBottom(8))
        sectionHeader(host, "传输记录", "与 ${current.name} 实时同步")
        val historyScroll = ScrollView(this).apply { clipToPadding = false }
        val history = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyScroll.addView(history)
        host.addView(historyScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val items = histories[current.url] ?: mutableListOf()
        if (items.isEmpty()) history.addView(label("连接成功后，消息和文件会显示在这里。", 14, secondaryText).apply { setPadding(dp(4), dp(18), 0, dp(18)) })
        items.takeLast(120).forEach { item ->
            if (item.optString("kind") == "message") {
                val from = item.optString("from", "设备")
                val box = card()
                box.addView(label(from, 12, secondaryText, true))
                box.addView(copyableMessage(item.optString("text")))
                history.addView(box, marginBottom(9))
            } else if (item.optString("kind") == "file") {
                val box = card()
                val from = item.optString("from", "设备")
                box.addView(label("$from · ${formatSize(item.optLong("size"))}", 12, secondaryText, true))
                val fileName = item.optString("name", "文件")
                val isImage = item.optString("contentType").startsWith("image/") || fileName.matches(Regex("(?i).*\\.(png|jpe?g|gif|webp|bmp|heic)$"))
                if (isImage) {
                    val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(subtleFill); contentDescription = fileName }
                    image.setOnClickListener { showImagePreview(image, fileName) }
                    box.addView(image, LinearLayout.LayoutParams(-1, dp(210)).apply { topMargin = dp(10) })
                    loadPreview(current, item, image)
                }
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
                row.addView(fileIcon(fileName), LinearLayout.LayoutParams(dp(30), dp(34)).apply { rightMargin = dp(10) })
                val name = label(fileName, 15, primaryText, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
                row.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
                val save = MaterialButton(this).apply { text = "保存"; isAllCaps = false; setOnClickListener { pendingDownload = item; savePicker.launch(fileName) } }
                row.addView(save)
                box.addView(row)
                history.addView(box, marginBottom(9))
            }
        }
        historyScroll.post { historyScroll.fullScroll(View.FOCUS_DOWN) }
        val compose = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(cardBackground)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), outline)
            }
        }
        val input = TextInputEditText(this).apply {
            hint = "发消息…"
            minLines = 1
            maxLines = 3
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            imeOptions = EditorInfo.IME_ACTION_SEND
            setTextColor(primaryText)
            setPadding(dp(12), dp(10), dp(8), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(subtleFill)
                cornerRadius = dp(12).toFloat()
            }
        }
        compose.addView(input, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        val file = TextView(this).apply {
            text = "＋"
            contentDescription = "添加文件"
            gravity = Gravity.CENTER
            textSize = 20f
            setTextColor(if (darkMode) 0xff8ab4ff.toInt() else 0xff245fb8.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(cardBackground)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), outline)
            }
            setOnClickListener { uploadPicker.launch(arrayOf("*/*")) }
        }
        val send = TextView(this).apply {
            text = "发送"
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (darkMode) 0xff3478f6.toInt() else 0xff2563eb.toInt())
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { sendMessage(input.text?.toString().orEmpty()) }
        }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { sendMessage(input.text?.toString().orEmpty()); true } else false }
        compose.addView(file, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(6) })
        compose.addView(send, LinearLayout.LayoutParams(dp(76), dp(44)))
        host.addView(compose, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(4) })
    }

    private fun renderPhoneTransfer(host: LinearLayout, peer: NearbyPhone) {
        val back = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "‹  附近手机"; isAllCaps = false
            setOnClickListener { selectedPhoneId = null; page = "连接"; render() }
        }
        host.addView(back, marginBottom(6))
        sectionHeader(host, peer.name, "手机直连 · 消息和文件不会经过电脑")
        activePhoneTransfers.values.filter { it.peer.id == peer.id }.sortedBy { it.id }.forEach { transfer ->
            val box = card()
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val status = label("${transfer.name} · ${transfer.status}", 13, primaryText, true)
            transfer.statusView = status
            row.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
            val action = MaterialButton(this).apply {
                text = when {
                    transfer.status == "已完成" -> "移除"
                    transfer.status.startsWith("已暂停") || transfer.status.startsWith("发送失败") -> if (transfer.peer.transferVersion >= 2) "继续" else "重新发送"
                    else -> "暂停"
                }
                isAllCaps = false
                setOnClickListener {
                    if (transfer.status == "已完成") {
                        activePhoneTransfers.remove(transfer.id)
                        render()
                    } else controlPhoneTransfer(transfer)
                }
            }
            transfer.actionView = action
            row.addView(action)
            box.addView(row)
            val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                isIndeterminate = transfer.status == "正在准备"
                progress = if (transfer.size > 0) ((transfer.completedBytes.coerceIn(0, transfer.size) * 1000) / transfer.size).toInt() else 0
            }
            transfer.progressView = progress
            box.addView(progress, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(6) })
            host.addView(box, marginBottom(8))
        }
        val historyScroll = ScrollView(this).apply { clipToPadding = false; isFillViewport = true }
        val history = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyScroll.addView(history)
        host.addView(historyScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val items = phoneHistories.getOrPut(peer.id) { mutableListOf() }
        if (items.isEmpty()) history.addView(label("向 ${peer.name} 发送消息或文件。", 14, secondaryText).apply { setPadding(dp(4), dp(18), 0, dp(18)) })
        synchronized(items) { items.toList() }.takeLast(120).forEach { item ->
            val box = card()
            box.addView(label(item.optString("from", "设备") + if (item.optBoolean("outgoing")) " · 已发送" else " · 收到", 12, secondaryText, true))
            if (item.optString("kind") == "message") {
                box.addView(copyableMessage(item.optString("text")))
            } else {
                val fileName = item.optString("name", "文件")
                val isImage = item.optString("contentType").startsWith("image/") || fileName.matches(Regex("(?i).*\\.(png|jpe?g|gif|webp|bmp|heic)$"))
                val local = File(item.optString("path"))
                if (isImage && local.isFile) {
                    val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(subtleFill); contentDescription = fileName }
                    BitmapFactory.decodeFile(local.absolutePath)?.let(image::setImageBitmap)
                    image.setOnClickListener { showImagePreview(image, fileName) }
                    box.addView(image, LinearLayout.LayoutParams(-1, dp(220)).apply { topMargin = dp(10) })
                }
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
                line.addView(fileIcon(fileName), LinearLayout.LayoutParams(dp(30), dp(34)).apply { rightMargin = dp(10) })
                line.addView(label("$fileName\n${formatSize(item.optLong("size"))}", 14, primaryText, true), LinearLayout.LayoutParams(0, -2, 1f))
                if (!item.optBoolean("outgoing")) line.addView(MaterialButton(this).apply { text = "保存"; isAllCaps = false; setOnClickListener { pendingDownload = item; savePicker.launch(fileName) } })
                box.addView(line)
            }
            history.addView(box, marginBottom(9))
        }
        val compose = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(cardBackground); cornerRadius = dp(18).toFloat(); setStroke(dp(1), outline) }
        }
        val input = TextInputEditText(this).apply {
            hint = "发消息…"; minLines = 1; maxLines = 3; textSize = 14f; gravity = Gravity.CENTER_VERTICAL or Gravity.START
            imeOptions = EditorInfo.IME_ACTION_SEND; setTextColor(primaryText); setPadding(dp(12), dp(10), dp(8), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(subtleFill); cornerRadius = dp(12).toFloat() }
        }
        compose.addView(input, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        val file = TextView(this).apply {
            text = "＋"; contentDescription = "添加文件"; gravity = Gravity.CENTER; textSize = 20f
            setTextColor(if (darkMode) 0xff8ab4ff.toInt() else 0xff245fb8.toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(cardBackground); cornerRadius = dp(14).toFloat(); setStroke(dp(1), outline) }
            setOnClickListener { uploadPicker.launch(arrayOf("*/*")) }
        }
        val send = TextView(this).apply {
            text = "发送"; gravity = Gravity.CENTER; textSize = 14f; setTextColor(Color.WHITE); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = android.graphics.drawable.GradientDrawable().apply { setColor(if (darkMode) 0xff3478f6.toInt() else 0xff2563eb.toInt()); cornerRadius = dp(14).toFloat() }
            setOnClickListener { sendPhoneMessage(peer, input) }
        }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { sendPhoneMessage(peer, input); true } else false }
        compose.addView(file, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(6) })
        compose.addView(send, LinearLayout.LayoutParams(dp(76), dp(44)))
        host.addView(compose, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(4) })
    }

    private fun updatePhoneTransferUi(transfer: PhoneFileTransfer) {
        main {
            transfer.statusView?.text = "${transfer.name} · ${transfer.status}"
            transfer.progressView?.apply {
                isIndeterminate = transfer.status == "正在准备"
                progress = if (transfer.size > 0) ((transfer.completedBytes.coerceIn(0, transfer.size) * 1000) / transfer.size).toInt() else 0
            }
            transfer.actionView?.apply {
                text = when {
                    transfer.status == "已完成" -> "移除"
                    transfer.status.startsWith("已暂停") || transfer.status.startsWith("发送失败") -> if (transfer.peer.transferVersion >= 2) "继续" else "重新发送"
                    else -> "暂停"
                }
            }
        }
    }

    private fun controlPhoneTransfer(transfer: PhoneFileTransfer) {
        if (transfer.status.startsWith("已暂停") || transfer.status.startsWith("发送失败")) {
            startPhoneTransfer(transfer)
            return
        }
        if (transfer.status == "已完成") return
        transfer.cancelled.set(true)
        transfer.status = "正在暂停"
        updatePhoneTransferUi(transfer)
        try { transfer.activeSocket?.close() } catch (_: Exception) { }
    }

    private fun startPhoneTransfer(transfer: PhoneFileTransfer) {
        if (!transfer.runGate.tryStart()) return
        val rotateIfAlreadyCompleted = !transfer.receiverStateObserved
        transfer.cancelled.set(false)
        transfer.status = "正在准备"
        updatePhoneTransferUi(transfer)
        main { if (selectedPhoneId == transfer.peer.id) render() }
        executePhoneTask(onRejected = {
            transfer.runGate.finish()
            transfer.receiverStateObserved = false
            transfer.status = "发送失败：后台队列已满，请稍后重试"
            updatePhoneTransferUi(transfer)
        }) {
            try {
                val resumable = transfer.peer.transferVersion >= 2
                val receipt = if (resumable) {
                    sendResumablePhoneFile(transfer.peer, transfer.uri, transfer.name, transfer.contentType, transfer.size,
                        transfer, rotateIfAlreadyCompleted)
                } else {
                    ensurePhoneTransferActive(transfer)
                    val sha256 = hashPhoneTransferSource(transfer.uri, transfer.size, transfer)
                    contentResolver.openInputStream(transfer.uri)?.use { stream ->
                        val time = System.currentTimeMillis()
                        val item = JSONObject().put("type", "file").put("id", transfer.id).put("fromId", phoneId)
                            .put("fromName", currentDeviceName()).put("toId", transfer.peer.id).put("name", transfer.name)
                            .put("contentType", transfer.contentType).put("size", transfer.size).put("sha256", sha256)
                            .put("time", time)
                        sendPhonePacket(transfer.peer, item, stream, transfer.size, transfer)
                        PhoneTransferReceipt(transfer.id, time)
                    } ?: throw java.io.IOException("无法读取文件")
                }
                if (transfer.cancelled.get() && transfer.status != "已完成")
                    throw java.util.concurrent.CancellationException("传输已暂停")
                if (!resumable) {
                    PhoneTransferFinalizer(
                        persistOutgoingHistory = {
                            appendPhoneHistory(transfer.peer.id, JSONObject().put("id", receipt.transferId).put("kind", "file")
                                .put("from", currentDeviceName()).put("name", transfer.name).put("contentType", transfer.contentType)
                                .put("size", transfer.size).put("time", receipt.time).put("outgoing", true), durable = true)
                        },
                        removeResumeJournal = { },
                        markCompleted = {
                            transfer.completedBytes = transfer.size
                            transfer.status = "已完成"
                        }
                    ).commit()
                } else {
                    transfer.completedBytes = transfer.size
                    transfer.status = "已完成"
                }
            } catch (error: Exception) {
                transfer.status = if (transfer.cancelled.get() || error is java.util.concurrent.CancellationException) {
                    if (transfer.peer.transferVersion >= 2) "已暂停" else "已暂停，继续时从头发送"
                } else "发送失败：${error.message ?: "无法连接设备"}"
            } finally {
                transfer.runGate.finish()
                transfer.activeSocket = null
                updatePhoneTransferUi(transfer)
                main { if (selectedPhoneId == transfer.peer.id) render() }
            }
        }
    }

    private fun ensurePhoneTransferActive(transfer: PhoneFileTransfer?) {
        if (destroyed) throw java.util.concurrent.CancellationException("应用已关闭")
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("后台任务已中断")
        if (transfer?.cancelled?.get() == true) throw java.util.concurrent.CancellationException("传输已暂停")
    }

    private fun sleepForTransferRetry(delayMillis: Long, routeGeneration: Long? = null) {
        var remaining = delayMillis
        while (remaining > 0) {
            if (destroyed || Thread.currentThread().isInterrupted)
                throw java.util.concurrent.CancellationException("后台传输已停止")
            if (routeGeneration != null && discoveryNetworkGeneration != routeGeneration) return
            try {
                val sleepMillis = minOf(remaining, 250L)
                Thread.sleep(sleepMillis)
                remaining -= sleepMillis
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.util.concurrent.CancellationException("后台传输已中断").also { it.initCause(interrupted) }
            }
        }
        if (destroyed || Thread.currentThread().isInterrupted)
            throw java.util.concurrent.CancellationException("后台传输已停止")
    }

    private fun showImagePreview(source: ImageView, fileName: String) {
        if (source.drawable == null) return
        val dialog = android.app.Dialog(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff111318.toInt())
        }
        val titleBar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(8), dp(10), dp(8)) }
        titleBar.addView(label(fileName, 14, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
        titleBar.addView(TextView(this).apply {
            text = "完成"; gravity = Gravity.CENTER; textSize = 14f; setTextColor(Color.WHITE); setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { dialog.dismiss() }
        })
        page.addView(titleBar)
        val ink = DrawingOverlayView(this) { dialog.dismiss() }
        val palette = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(8)) }
        val inkColors = listOf(Color.RED, 0xffff9800.toInt(), Color.YELLOW, 0xff36c275.toInt(), 0xff3478f6.toInt(), Color.WHITE, Color.BLACK)
        val colorButtons = mutableListOf<Pair<View, Int>>()
        var eraserButton: TextView? = null
        inkColors.forEach { color ->
            val swatch = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(color)
                    setStroke(dp(if (color == Color.RED) 3 else 1), if (color == Color.RED) 0xff76a7ff.toInt() else 0xff89909d.toInt())
                }
                setOnClickListener {
                    ink.setBrushColor(color)
                    ink.setEraserEnabled(false)
                    eraserButton?.apply { text = "橡皮擦"; setTextColor(0xffc5cad2.toInt()); setBackgroundColor(Color.TRANSPARENT) }
                    colorButtons.forEach { (button, buttonColor) ->
                        button.background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(buttonColor)
                            setStroke(dp(if (buttonColor == color) 3 else 1), if (buttonColor == color) 0xff76a7ff.toInt() else 0xff89909d.toInt())
                        }
                    }
                }
            }
            colorButtons.add(swatch to color)
            palette.addView(swatch, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) })
        }
        eraserButton = TextView(this).apply {
            text = "橡皮擦"; gravity = Gravity.CENTER; textSize = 13f; setTextColor(0xffc5cad2.toInt()); setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                val enabled = !ink.isEraserEnabled()
                ink.setEraserEnabled(enabled)
                text = if (enabled) "✓ 橡皮擦" else "橡皮擦"
                setTextColor(if (enabled) Color.WHITE else 0xffc5cad2.toInt())
                setBackgroundColor(if (enabled) 0xff315ea8.toInt() else Color.TRANSPARENT)
            }
        }
        palette.addView(eraserButton, LinearLayout.LayoutParams(-2, dp(40)))
        page.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(palette, ViewGroup.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        val stage = FrameLayout(this).apply { setBackgroundColor(0xff111318.toInt()) }
        val enlarged = ImageView(this).apply { setImageDrawable(source.drawable); scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = fileName }
        stage.addView(enlarged, FrameLayout.LayoutParams(-1, -1))
        stage.addView(ink, FrameLayout.LayoutParams(-1, -1))
        page.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(12)) }
        actions.addView(TextView(this).apply {
            text = "清除涂鸦"; textSize = 13f; gravity = Gravity.CENTER; setTextColor(0xffc5cad2.toInt()); setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { ink.clear() }
        })
        actions.addView(MaterialButton(this).apply {
            text = "保存标注图"; isAllCaps = false
            setOnClickListener {
                if (stage.width <= 0 || stage.height <= 0) return@setOnClickListener
                val bitmap = Bitmap.createBitmap(stage.width, stage.height, Bitmap.Config.ARGB_8888)
                stage.draw(Canvas(bitmap))
                pendingAnnotatedBitmap = bitmap
                annotatedImagePicker.launch(File(fileName).nameWithoutExtension + "-标注.png")
            }
        })
        page.addView(actions)
        dialog.setContentView(page)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(0.72f)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setBackgroundBlurRadius(dp(24))
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun sendPhoneMessage(peer: NearbyPhone, input: TextInputEditText) {
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        val item = JSONObject().put("type", "message").put("id", UUID.randomUUID().toString()).put("fromId", phoneId).put("fromName", currentDeviceName()).put("toId", peer.id).put("text", text).put("time", System.currentTimeMillis())
        executePhoneTask {
            try { sendPhoneRequestWithRetry(peer, item); appendPhoneHistory(peer.id, JSONObject(item.toString()).put("kind", "message").put("from", currentDeviceName()).put("outgoing", true)); main { if (selectedPhoneId == peer.id) render() } }
            catch (e: Exception) { toast("发送失败：${e.message ?: "无法连接设备"}") }
        }
    }

    private fun copyableMessage(text: String): TextView = label(text, 16, primaryText).apply {
        setPadding(0, dp(6), 0, 0)
        setTextIsSelectable(true)
        setOnLongClickListener {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Nearlink 消息", text))
            toast("已复制消息")
            true
        }
    }

    private fun confirmRemovePhone(peer: NearbyPhone) = confirmRemovePhone(peer.id, peer.name)

    private fun confirmRemovePhone(peerId: String, peerName: String) {
        AlertDialog.Builder(this)
            .setTitle("移除 $peerName？")
            .setMessage("从本机已配对列表移除，并清除本机聊天记录。之后可重新申请配对。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除") { _, _ ->
                val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
                val trusted = prefs.getStringSet("trustedPhoneIds", emptySet()).orEmpty().toMutableSet()
                trusted.remove(peerId)
                prefs.edit().putStringSet("trustedPhoneIds", trusted).apply()
                val names = try { JSONObject(prefs.getString("trustedPhoneNames", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                names.remove(peerId)
                prefs.edit().putString("trustedPhoneNames", names.toString()).apply()
                phoneHistories.remove(peerId)
                savePhoneHistories()
                if (selectedPhoneId == peerId) { selectedPhoneId = null; page = "连接" }
                render()
            }
            .show()
    }

    private fun computerSelectionKey(device: Desktop): String = device.deviceId.ifBlank { device.url }

    private fun confirmRemoveSelectedDevices() {
        val computerKeys = selectedPairedComputerIds.toSet()
        val phoneIds = selectedPairedPhoneIds.toSet()
        val computers = devices.filter { computerSelectionKey(it) in computerKeys }
        val phones = phoneIds.map { id -> id to (nearbyPhones[id]?.name ?: trustedPhoneName(id)) }
        if (computers.isEmpty() && phones.isEmpty()) return
        val names = (computers.map { "${it.name} · 电脑" } + phones.map { "${it.second} · 手机" })
        AlertDialog.Builder(this)
            .setTitle("移除所选设备？")
            .setMessage("将从本机已配对列表移除以下设备，并清除本机对应的聊天记录：\n\n${names.joinToString("\n")}\n\n之后可以重新申请配对。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除 ${names.size} 台") { _, _ ->
                computers.forEach { device ->
                    sockets.remove(device.url)?.close(1000, "removed")
                    histories.remove(device.url)
                }
                val removedKeys = computers.map(::computerSelectionKey).toSet()
                devices.removeAll { computerSelectionKey(it) in removedKeys }
                selected = if (devices.isEmpty()) 0 else selected.coerceIn(0, devices.lastIndex)
                val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
                val trusted = prefs.getStringSet("trustedPhoneIds", emptySet()).orEmpty().toMutableSet()
                phoneIds.forEach { id ->
                    trusted.remove(id)
                    phoneHistories.remove(id)
                }
                prefs.edit().putStringSet("trustedPhoneIds", trusted).apply()
                val trustedNames = try { JSONObject(prefs.getString("trustedPhoneNames", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                phoneIds.forEach { trustedNames.remove(it) }
                val fingerprints = try { JSONObject(prefs.getString("trustedPhoneFingerprints", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                val pairKeys = try { JSONObject(prefs.getString("trustedPhonePairKeys", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                phoneIds.forEach { fingerprints.remove(it); pairKeys.remove(it) }
                val editor = prefs.edit().putString("trustedPhoneNames", trustedNames.toString())
                    .putString("trustedPhoneFingerprints", fingerprints.toString())
                    .putString("trustedPhonePairKeys", pairKeys.toString())
                computers.forEach { editor.remove("peerToken:${it.deviceId}") }
                editor.apply()
                savePhoneHistories()
                if (selectedPhoneId?.let(phoneIds::contains) == true) {
                    selectedPhoneId = null
                    page = "连接"
                }
                selectedPairedComputerIds.clear()
                selectedPairedPhoneIds.clear()
                saveDevices()
                render()
                updateStatus()
            }
            .show()
    }

    private fun trustedPhoneName(id: String): String {
        val names = try { JSONObject(getSharedPreferences("nearlink", MODE_PRIVATE).getString("trustedPhoneNames", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        return names.optString(id).ifBlank { "手机设备 · ${id.take(8)}" }
    }

    private fun saveTrustedPhoneName(id: String, name: String) {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val names = try { JSONObject(prefs.getString("trustedPhoneNames", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        names.put(id, name)
        prefs.edit().putString("trustedPhoneNames", names.toString()).apply()
    }

    private fun trustedPhoneFingerprint(id: String): String? = try {
        JSONObject(getSharedPreferences("nearlink", MODE_PRIVATE).getString("trustedPhoneFingerprints", "{}") ?: "{}")
            .optString(id).takeIf(String::isNotBlank)
    } catch (_: Exception) { null }

    private fun saveTrustedPhoneFingerprint(id: String, fingerprint: String) {
        if (fingerprint.length != 64 || !fingerprint.all { it.digitToIntOrNull(16) != null }) return
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val pins = try { JSONObject(prefs.getString("trustedPhoneFingerprints", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        pins.put(id, fingerprint.uppercase())
        prefs.edit().putString("trustedPhoneFingerprints", pins.toString()).apply()
    }

    private fun trustedPhonePairKey(id: String): String? = try {
        JSONObject(getSharedPreferences("nearlink", MODE_PRIVATE).getString("trustedPhonePairKeys", "{}") ?: "{}")
            .optString(id).takeIf(String::isNotBlank)
    } catch (_: Exception) { null }

    private fun saveTrustedPhonePairKey(id: String, key: String) {
        if (!key.matches(Regex("[A-Za-z0-9_-]{40,48}"))) return
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val keys = try { JSONObject(prefs.getString("trustedPhonePairKeys", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        keys.put(id, key)
        prefs.edit().putString("trustedPhonePairKeys", keys.toString()).apply()
    }

    private fun approvePhonePeer(peer: NearbyPhone): Boolean {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        if (prefs.getStringSet("trustedPhoneIds", emptySet()).orEmpty().contains(peer.id) &&
            !trustedPhoneFingerprint(peer.id).isNullOrBlank() && !trustedPhonePairKey(peer.id).isNullOrBlank()) return true
        val gate = CountDownLatch(1)
        val existing = pendingPhoneApprovals.putIfAbsent(peer.id, gate)
        if (existing != null) return existing.await(60, java.util.concurrent.TimeUnit.SECONDS) &&
            getSharedPreferences("nearlink", MODE_PRIVATE).getStringSet("trustedPhoneIds", emptySet()).orEmpty().contains(peer.id)
        handler.post {
            if (destroyed || isFinishing) { gate.countDown(); return@post }
            val dialog = AlertDialog.Builder(this)
                .setTitle("允许手机连接？")
                .setMessage("${peer.name} 想与你建立手机直连。允许后可互相发送消息和文件。")
                .setNegativeButton("拒绝") { _, _ -> gate.countDown() }
                .setPositiveButton("允许") { _, _ ->
                    val accepted = prefs.getStringSet("trustedPhoneIds", emptySet()).orEmpty().toMutableSet()
                    accepted.add(peer.id)
                    prefs.edit().putStringSet("trustedPhoneIds", accepted).apply()
                    saveTrustedPhoneFingerprint(peer.id, peer.fingerprint)
                    saveTrustedPhoneName(peer.id, peer.name)
                    gate.countDown()
                }
                .create()
            dialog.setOnCancelListener { gate.countDown() }
            dialog.show()
        }
        val completed = gate.await(60, java.util.concurrent.TimeUnit.SECONDS)
        pendingPhoneApprovals.remove(peer.id, gate)
        return completed && prefs.getStringSet("trustedPhoneIds", emptySet()).orEmpty().contains(peer.id)
    }

    private fun uploadToPhone(uri: Uri) {
        val peer = selectedPhoneId?.let { nearbyPhones[it] } ?: return upload(uri)
        val name = queryName(uri) ?: "文件"
        val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (size < 0L || size > 1024L * 1024 * 1024) { toast("文件大小无效或超过 1 GB"); return }
        val type = contentResolver.getType(uri) ?: "application/octet-stream"
        val transfer = PhoneFileTransfer(UUID.randomUUID().toString(), peer, uri, name, type, size)
        activePhoneTransfers[transfer.id] = transfer
        startPhoneTransfer(transfer)
    }

    private data class PhoneOutgoingTransfer(
        val id: String,
        val time: Long,
        val fromName: String,
        val reusedJournal: Boolean
    )

    private open class PermanentTransferException(message: String) : java.io.IOException(message)
    private class DesktopTransferRejectedException(message: String) : PermanentTransferException(message)

    private fun sendResumablePhoneFile(
        peer: NearbyPhone,
        uri: Uri,
        name: String,
        contentType: String,
        size: Long,
        progress: PhoneFileTransfer? = null,
        rotateIfAlreadyCompleted: Boolean = false
    ): PhoneTransferReceipt {
        val sha256 = hashPhoneTransferSource(uri, size, progress)
        val journalKey = phoneTransferJournalKey(peer.id, name, contentType, size, sha256)
        val lock = phoneUploadLocks[(journalKey.hashCode() and Int.MAX_VALUE) % phoneUploadLocks.size]
        return synchronized(lock) {
            val receipt = sendResumablePhoneFileLocked(peer, uri, name, contentType, size, sha256,
                journalKey, legacyPhoneTransferJournalKey(peer.id, uri.toString(), name, contentType, size, sha256),
                progress, rotateIfAlreadyCompleted)
            ensurePhoneTransferActive(progress)
            PhoneTransferFinalizer(
                persistOutgoingHistory = {
                    appendPhoneHistory(peer.id, JSONObject().put("id", receipt.transferId).put("kind", "file")
                        .put("from", currentDeviceName()).put("name", name).put("contentType", contentType)
                        .put("size", size).put("time", receipt.time).put("outgoing", true), durable = true)
                },
                removeResumeJournal = {
                    if (receipt.resumeJournalKey != null && !removePhoneTransfer(receipt.resumeJournalKey, receipt.transferId))
                        throw java.io.IOException("无法保存已完成的传输状态；请重试")
                },
                markCompleted = {
                    progress?.completedBytes = size
                    progress?.status = "已完成"
                }
            ).commit()
            receipt
        }
    }

    private fun hashPhoneTransferSource(uri: Uri, expectedSize: Long, progress: PhoneFileTransfer?): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var actualSize = 0L
        contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                ensurePhoneTransferActive(progress)
                val count = input.read(buffer)
                if (count < 0) break
                actualSize += count
                if (actualSize > expectedSize) throw java.io.IOException("文件发送期间大小发生变化")
                digest.update(buffer, 0, count)
            }
        } ?: throw java.io.IOException("无法读取文件")
        if (actualSize != expectedSize) throw java.io.IOException("文件发送期间大小发生变化")
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun sendResumablePhoneFileLocked(
        peer: NearbyPhone,
        uri: Uri,
        name: String,
        contentType: String,
        size: Long,
        sha256: String,
        journalKey: String,
        legacyJournalKey: String,
        progress: PhoneFileTransfer?,
        rotateIfAlreadyCompleted: Boolean
    ): PhoneTransferReceipt {
        var journal = getOrCreatePhoneTransfer(journalKey, legacyJournalKey)
        fun metadataFor(current: PhoneOutgoingTransfer) = JSONObject().put("protocolVersion", 2)
            .put("transferId", current.id).put("fromId", phoneId).put("fromName", current.fromName)
            .put("toId", peer.id).put("name", name).put("contentType", contentType).put("size", size)
            .put("sha256", sha256).put("time", current.time)
        var metadata = metadataFor(journal)
        ensurePhoneTransferActive(progress)
        progress?.status = "正在连接"; progress?.let(::updatePhoneTransferUi)
        sendPhoneRequestWithRetry(peer, JSONObject(metadata.toString()).put("type", "file-start"), progress)
        var status = sendPhoneRequestWithRetry(peer, JSONObject(metadata.toString()).put("type", "file-status"), progress)
        var offset = status.optLong("offset", -1)
        var completed = TransferOffsetRules.isCompletedStatus(offset, status.has("completed"),
            status.optBoolean("completed", false), size)
        if (!TransferOffsetRules.isValidStatus(offset, completed, size))
            throw java.io.IOException("接收设备返回的断点位置无效")
        progress?.receiverStateObserved = true
        if (completed && journal.reusedJournal && rotateIfAlreadyCompleted) {
            if (!removePhoneTransfer(journalKey, journal.id))
                throw java.io.IOException("上次文件已送达，但无法更新续传记录；请稍后重试")
            journal = getOrCreatePhoneTransfer(journalKey, legacyJournalKey)
            metadata = metadataFor(journal)
            sendPhoneRequestWithRetry(peer, JSONObject(metadata.toString()).put("type", "file-start"), progress)
            status = sendPhoneRequestWithRetry(peer, JSONObject(metadata.toString()).put("type", "file-status"), progress)
            offset = status.optLong("offset", -1)
            completed = TransferOffsetRules.isCompletedStatus(offset, status.has("completed"),
                status.optBoolean("completed", false), size)
            if (!TransferOffsetRules.isValidStatus(offset, completed, size))
                throw java.io.IOException("接收设备返回的断点位置无效")
        }
        progress?.completedBytes = offset
        progress?.status = "正在发送"; progress?.let(::updatePhoneTransferUi)

        var source = contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法读取文件")
        try {
            skipInputFully(source, offset)
            while (offset < size) {
                ensurePhoneTransferActive(progress)
                val count = minOf(PhoneTransferStore.chunkLimit.toLong(), size - offset).toInt()
                val bytes = ByteArray(count)
                readExactly(source, bytes)
                val currentOffset = offset
                offset = PhoneSocketChunkSender(
                    networkGeneration = { discoveryNetworkGeneration },
                    sendChunk = { chunkOffset, chunk ->
                        val header = JSONObject(metadata.toString()).put("type", "file-chunk")
                            .put("offset", chunkOffset).put("chunkSize", chunk.size)
                        sendPhonePacket(peer, header, chunk.inputStream(), chunk.size.toLong(), progress)
                            .optLong("offset", -1)
                    },
                    queryOffset = {
                        sendPhoneRequestWithRetry(peer,
                            JSONObject(metadata.toString()).put("type", "file-status"), progress)
                            .optLong("offset", -1)
                    },
                    ensureActive = { ensurePhoneTransferActive(progress) },
                    isPermanentFailure = { it is PermanentTransferException || it is InvalidChunkStatusException },
                    waitBeforeRetry = { delay, generation -> sleepForTransferRetry(delay, generation) },
                    onOffsetAdvanced = { next ->
                        offset = next
                        progress?.completedBytes = next
                        progress?.status = "正在发送"
                        progress?.let(::updatePhoneTransferUi)
                    }
                ).send(currentOffset, bytes)
                if (offset != currentOffset + count) {
                    source.close()
                    source = contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法重新读取文件")
                    skipInputFully(source, offset)
                }
            }
        } finally { source.close() }

        ensurePhoneTransferActive(progress)
        if (!hashPhoneTransferSource(uri, size, progress).equals(sha256, ignoreCase = true))
            throw PermanentTransferException("发送期间源文件内容发生变化；接收设备未提交文件")
        sendPhoneRequestWithRetry(peer, JSONObject(metadata.toString()).put("type", "file-complete"), progress)
        return PhoneTransferReceipt(journal.id, journal.time, journalKey)
    }

    private fun skipInputFully(input: InputStream, targetOffset: Long) {
        val buffer = ByteArray(64 * 1024)
        var skipped = 0L
        while (skipped < targetOffset) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), targetOffset - skipped).toInt())
            if (count < 0) throw java.io.IOException("文件读取提前结束")
            skipped += count
        }
    }

    private fun readExactly(input: InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw java.io.IOException("文件读取提前结束")
            offset += count
        }
    }

    private fun phoneTransferJournalKey(peerId: String, name: String, type: String, size: Long, hash: String): String =
        transferJournalKey("$peerId\n$name\n$type\n$size\n$hash")

    private fun legacyPhoneTransferJournalKey(peerId: String, uri: String, name: String, type: String, size: Long, hash: String): String =
        transferJournalKey("$peerId\n$uri\n$name\n$type\n$size\n$hash")

    private fun transferJournalKey(identity: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun getOrCreatePhoneTransfer(key: String, legacyKey: String): PhoneOutgoingTransfer = synchronized(phoneTransferJournalLock) {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val journalKey = "phoneTransferJournal"
        val snapshot = readTransferJournal(prefs, journalKey)
        val journal = snapshot.journal
        pruneTransferJournal(journal)
        val existing = (journal.optJSONObject(key) ?: journal.optJSONObject(legacyKey))?.takeIf {
            TransferJournalStore.isValidTransferId(it.optString("id")) && it.optLong("time", 0L) > 0L &&
                it.optString("fromName").isNotBlank()
        }
        if (existing != null && key != legacyKey && !journal.has(key)) {
            journal.remove(legacyKey)
            journal.put(key, existing)
        }
        if (existing != null) {
            val transfer = PhoneOutgoingTransfer(existing.getString("id"), existing.getLong("time"), existing.getString("fromName"), reusedJournal = true)
            journal.put(key, JSONObject().put("id", transfer.id).put("time", transfer.time)
                .put("updatedAt", System.currentTimeMillis()).put("fromName", transfer.fromName))
            if (!commitTransferJournal(prefs, journalKey, snapshot, journal)) throw java.io.IOException("无法更新传输断点记录")
            return@synchronized transfer
        }
        val transfer = PhoneOutgoingTransfer(UUID.randomUUID().toString().replace("-", ""), System.currentTimeMillis(), currentDeviceName(), reusedJournal = false)
        journal.put(key, JSONObject().put("id", transfer.id).put("time", transfer.time)
            .put("updatedAt", transfer.time).put("fromName", transfer.fromName))
        pruneTransferJournal(journal)
        if (!commitTransferJournal(prefs, journalKey, snapshot, journal)) throw java.io.IOException("无法保存传输断点记录")
        transfer
    }

    private fun readTransferJournal(prefs: android.content.SharedPreferences, key: String): TransferJournalStore.Snapshot =
        TransferJournalStore.read(prefs.getString(key, null), prefs.getString("$key.backup", null))

    private fun commitTransferJournal(
        prefs: android.content.SharedPreferences,
        key: String,
        snapshot: TransferJournalStore.Snapshot,
        journal: JSONObject
    ): Boolean {
        val write = TransferJournalStore.prepareWrite(journal.toString())
        val editor = prefs.edit().putString(key, write.primary)
        write.backup?.let { editor.putString("$key.backup", it) }
        return editor.commit()
    }

    private fun pruneTransferJournal(journal: JSONObject) {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        val keys = journal.keys().asSequence().toList()
        for (key in keys) {
            val item = journal.optJSONObject(key)
            // Legacy sender records have no timestamp. Keep their transfer IDs
            // once and migrate them on access rather than breaking resumptions.
            if (item != null && item.optLong("updatedAt", item.optLong("time", 0L)) in 1 until cutoff) journal.remove(key)
        }
        if (journal.length() > 256) {
            val oldest = journal.keys().asSequence().mapNotNull { key ->
                val item = journal.optJSONObject(key) ?: return@mapNotNull null
                key to item.optLong("updatedAt", item.optLong("time", Long.MAX_VALUE))
            }.sortedBy { it.second }.take(journal.length() - 256).map { it.first }.toList()
            oldest.forEach(journal::remove)
        }
    }

    private fun removePhoneTransfer(key: String, id: String): Boolean = synchronized(phoneTransferJournalLock) {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val journalKey = "phoneTransferJournal"
        val snapshot = readTransferJournal(prefs, journalKey)
        val journal = snapshot.journal
        TransferJournalStore.removeIfMatches(journal, key, id) { updated ->
            commitTransferJournal(prefs, journalKey, snapshot, JSONObject(updated))
        }
    }

    private fun sendPhoneRequestWithRetry(peer: NearbyPhone, header: JSONObject, progress: PhoneFileTransfer? = null): JSONObject {
        return PhoneSocketRequestSender(
            networkGeneration = { discoveryNetworkGeneration },
            sendPacket = { sendPhonePacket(peer, header, null, null, progress) },
            ensureActive = { ensurePhoneTransferActive(progress) },
            isPermanentFailure = { it is PermanentTransferException },
            waitBeforeRetry = ::sleepForTransferRetry
        ).execute()
    }

    private fun sendPhonePacket(peer: NearbyPhone, header: JSONObject, stream: InputStream?, size: Long?, progress: PhoneFileTransfer? = null): JSONObject {
        val requestType = header.optString("type")
        ensurePhoneTransferActive(progress)
        val routeSnapshot = awaitWifiRouteForTransfer(checkActive = { ensurePhoneTransferActive(progress) })
        // Resolve the peer again for every retry: a Wi-Fi/AP handoff can change
        // its LAN address while the transfer retains the original peer snapshot.
        val currentPeer = nearbyPhones[peer.id]?.takeIf {
            NearbyRouteFreshness.isCurrent(it.routeGeneration, it.lastSeen, discoveryNetworkGeneration, System.currentTimeMillis())
        } ?: throw java.io.IOException("正在重新搜索附近的设备，请稍后重试")
        val trustedFingerprint = trustedPhoneFingerprint(currentPeer.id)
        if (requestType != "pair") {
            val pairKey = trustedPhonePairKey(currentPeer.id)
                ?: throw PermanentTransferException("该手机配对信息不完整，请移除设备后重新配对")
            header.put("pairAuth", pairKey)
        }
        if (requestType == "pair") {
            if (trustedFingerprint != null && !trustedFingerprint.equals(currentPeer.fingerprint, ignoreCase = true))
                throw PermanentTransferException("设备安全身份已变化，请移除后重新配对")
        } else if (trustedFingerprint.isNullOrBlank() || !trustedFingerprint.equals(currentPeer.fingerprint, ignoreCase = true)) {
            throw PermanentTransferException("设备安全身份已变化或尚未配对，请重新配对")
        }
        val socket = Socket()
        activePhoneOutboundSockets.add(socket)
        val attemptTimeoutMillis = phonePacketTimeoutMillis(requestType, size ?: header.optLong("size", 0L))
        var attemptDeadline: java.util.concurrent.ScheduledFuture<*>? = null
        progress?.activeSocket = socket
        try { socket.use {
            attemptDeadline = socketDeadlineExecutor.schedule(
                { try { socket.close() } catch (_: Exception) { } },
                attemptTimeoutMillis, TimeUnit.MILLISECONDS
            )
            // Register first, then validate the route snapshot. A route callback
            // either sees and closes this socket or this check rejects a stale one.
            if (!routeSnapshot.isCurrent(activeWifiNetwork, discoveryNetworkGeneration))
                throw java.io.IOException("Wi-Fi 网络已切换，正在通过新网络重试")
            routeSnapshot.endpoint.bindSocket(socket)
            ensurePhoneTransferActive(progress)
            socket.connect(java.net.InetSocketAddress(currentPeer.address, currentPeer.port), 5000)
            val tlsSocket = phoneTlsIdentity.pinnedClientContext(currentPeer.fingerprint).socketFactory
                .createSocket(socket, currentPeer.address, currentPeer.port, true) as SSLSocket
            tlsSocket.enabledProtocols = tlsSocket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            tlsSocket.soTimeout = attemptTimeoutMillis.toInt()
            tlsSocket.startHandshake()
            val output = DataOutputStream(tlsSocket.getOutputStream())
            PhoneSocketFrame.writeFrame(output, header, 16 * 1024)
            if (stream != null && size != null) { val buffer = ByteArray(64 * 1024); var remaining = size; while (remaining > 0) { ensurePhoneTransferActive(progress); val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt()); if (n < 0) throw java.io.IOException("文件读取提前结束"); output.write(buffer, 0, n); remaining -= n }; output.flush() }
            val input = DataInputStream(tlsSocket.getInputStream())
            val ack = PhoneSocketFrame.readFrame(input, 8 * 1024)
            if (!ack.optBoolean("ok")) {
                val message = ack.optString("error", "对方未接收")
                if (ack.optBoolean("retryable")) throw java.io.IOException(message)
                throw PermanentTransferException(message)
            }
            if (header.optString("type").startsWith("file-") && ack.optInt("protocolVersion", -1) != 2)
                throw PermanentTransferException("接收设备返回了不兼容的传输协议响应")
            return ack
        } } finally {
            attemptDeadline?.cancel(false)
            activePhoneOutboundSockets.remove(socket)
            if (progress?.activeSocket === socket) progress.activeSocket = null
        }
    }

    private fun phonePacketTimeoutMillis(requestType: String, size: Long): Long = when (requestType) {
        // Pairing can legitimately wait for the other user to approve the request.
        "pair" -> 65_000L
        // The receiver hashes and commits the complete file before acknowledging it.
        // Completing a large transfer re-hashes the durable file before it
        // can be exposed in history. Scale the acknowledgement deadline so
        // slower phone storage does not trigger repeated full-file hashing.
        "file-complete" -> (TimeUnit.MINUTES.toMillis(10) +
            (size.coerceAtLeast(0L) / (1024L * 1024L)) * TimeUnit.SECONDS.toMillis(2))
            .coerceAtMost(TimeUnit.HOURS.toMillis(1))
        // Java Socket has no write timeout. Close stalled writes so the existing
        // status-query/resume/retry path can take over instead of hanging forever.
        "file-chunk" -> (30_000L + (size.coerceAtLeast(0L) / (64L * 1024L)) * 4_000L)
            .coerceIn(45_000L, TimeUnit.MINUTES.toMillis(8))
        // The legacy one-shot protocol may carry a large file; budget for slow
        // LAN links instead of imposing the same fixed timeout as a control packet.
        "file" -> (60_000L + (size.coerceAtLeast(0L) / (64L * 1024L)) * 1_000L)
            .coerceIn(TimeUnit.MINUTES.toMillis(2), TimeUnit.HOURS.toMillis(6))
        else -> 30_000L
    }

    private fun connectAll() {
        devices.forEach { device ->
            if (!device.url.startsWith("https://", ignoreCase = true) || device.fingerprint.length != 64) {
                Log.w("NearlinkSecurity", "Skipping legacy unpinned desktop pairing; secure re-pair is required")
                return@forEach
            }
            val uri = URI(device.url)
            val builder = HttpUrl.Builder().scheme(uri.scheme).host(uri.host).port(if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80).addPathSegments("ws")
                .addQueryParameter("code", device.code).addQueryParameter("session", device.session).addQueryParameter("name", currentDeviceName()).addQueryParameter("kind", "phone")
            lanHttpClient(pinnedFingerprint = device.fingerprint).newWebSocket(Request.Builder().url(builder.build()).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sockets[device.url] = webSocket
                    device.deviceId.takeIf { it.isNotBlank() }?.let {
                        nearbyDesktops[it] = NearbyDesktop(it, device.name, device.url, System.currentTimeMillis(), discoveryNetworkGeneration, device.fingerprint)
                    }
                    refreshIdentity(device)
                    main { updateStatus(); if (page == "连接" || (devices.getOrNull(selected)?.url == device.url)) render() }
                }
                override fun onMessage(webSocket: WebSocket, text: String) { receive(device, text) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { sockets.remove(device.url, webSocket); main { updateStatus(); render() }; reconnect(device) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { sockets.remove(device.url, webSocket); main { updateStatus(); render() }; reconnect(device) }
            })
        }
        updateStatus()
    }

    private fun beginNearbySearch(clearResults: Boolean, refreshUi: Boolean = true) {
        if (clearResults) {
            nearbyPhones.clear()
            nearbyDesktops.entries.removeIf { entry -> devices.none { it.deviceId == entry.key && sockets.containsKey(it.url) } }
        }
        nearbyScanning = true
        handler.removeCallbacks(stopNearbyScanRunnable)
        handler.postDelayed(stopNearbyScanRunnable, nearbyScanDurationMs)
        if (refreshUi && page == "连接") render()
    }

    /** Wait for the Wi-Fi route used by LAN transfers instead of silently falling back to cellular. */
    private fun awaitWifiNetworkForTransfer(
        checkActive: (() -> Unit)? = null,
        timeoutMillis: Long = 30_000L
    ): android.net.Network = awaitWifiRouteForTransfer(checkActive, timeoutMillis).endpoint

    private fun awaitWifiRouteForTransfer(
        checkActive: (() -> Unit)? = null,
        timeoutMillis: Long = 30_000L
    ): LanRouteSnapshot<android.net.Network> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        wifiNetworkStateLock.lock()
        try {
            while (true) {
                checkActive?.invoke()
                if (destroyed) throw java.io.IOException("应用已关闭")
                activeWifiNetwork?.let { return LanRouteSnapshot(it, discoveryNetworkGeneration) }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) throw java.io.IOException("等待 Wi-Fi 网络恢复超时；传输断点已保留")
                wifiNetworkChanged.awaitNanos(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(500)))
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.IOException("等待 Wi-Fi 网络恢复时已中断；传输断点已保留", interrupted)
        } finally {
            wifiNetworkStateLock.unlock()
        }
    }

    private fun startDiscovery() {
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("nearlink-discovery").apply { setReferenceCounted(false); acquire() }
            val connectivity = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            var wifiLinkProperties: android.net.LinkProperties? = null
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                private fun restartNetworkBoundConnections() {
                    discoveryNetworkGeneration++
                    activeDiscoverySockets.forEach { try { it.close() } catch (_: Exception) { } }
                    // OkHttp clients share this pool across LAN calls. Drop keep-alive
                    // sockets from the old Wi-Fi route so resumable HTTP transfers
                    // reconnect using the newly selected Network on their next attempt.
                    http.connectionPool.evictAll()
                    activeDesktopTransferCalls.forEach { try { it.cancel() } catch (_: Exception) { } }
                    // Force direct transfers and WebSockets to reconnect through the
                    // current Wi-Fi route, preserving acknowledged transfer offsets.
                    activePhoneTransfers.values.forEach { try { it.activeSocket?.close() } catch (_: Exception) { } }
                    activePhoneOutboundSockets.forEach { try { it.close() } catch (_: Exception) { } }
                    activePhoneServerClients.forEach { try { it.close() } catch (_: Exception) { } }
                    sockets.values.forEach { try { it.close(1001, "Wi-Fi network changed") } catch (_: Exception) { } }
                }

                private fun updateWifiNetwork(network: android.net.Network?) {
                    val changed = wifiNetworkStateLock.run {
                        lock()
                        try {
                            if (activeWifiNetwork == network) false
                            else {
                                activeWifiNetwork = network
                                wifiNetworkChanged.signalAll()
                                true
                            }
                        } finally { unlock() }
                    }
                    if (!changed) return
                    wifiLinkProperties = null
                    restartNetworkBoundConnections()
                }
                override fun onAvailable(network: android.net.Network) {
                    updateWifiNetwork(network)
                }
                override fun onLost(network: android.net.Network) {
                    if (activeWifiNetwork == network) updateWifiNetwork(null)
                }
                override fun onLinkPropertiesChanged(network: android.net.Network, linkProperties: android.net.LinkProperties) {
                    // Ignore delayed callbacks from a Wi-Fi network that is no
                    // longer selected; they must not switch the app back to it.
                    if (activeWifiNetwork != network) return
                    val previous = wifiLinkProperties
                    wifiLinkProperties = linkProperties
                    // A DHCP renewal can change addresses without replacing the
                    // Network object. Reopen LAN sockets so they use fresh routes.
                    if (previous != null && previous != linkProperties)
                        restartNetworkBoundConnections()
                }
            }
            val wifiRequest = android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connectivity.registerNetworkCallback(wifiRequest, callback)
            discoveryNetworkCallback = callback
            discoveryThread = Thread {
                while (!destroyed && !Thread.currentThread().isInterrupted) {
                    val networkGeneration = discoveryNetworkGeneration
                    val wifiNetwork = activeWifiNetwork
                    try {
                        MulticastSocket(51462).use { socket ->
                            MulticastSocket(51622).use { fallbackSocket ->
                            val group = InetAddress.getByName("239.255.42.99")
                            val receivers = listOf(socket, fallbackSocket)
                            activeDiscoverySockets = receivers
                            wifiNetwork?.let { network -> receivers.forEach(network::bindSocket) }
                            receivers.forEach { listener ->
                                listener.reuseAddress = true
                                listener.soTimeout = 350
                                listener.joinGroup(group)
                            }
                            val targets = listOf(51462, 51622).map { java.net.InetSocketAddress(group, it) }
                            var lastBeacon = 0L
                            while (!destroyed && !Thread.currentThread().isInterrupted && networkGeneration == discoveryNetworkGeneration) {
                                if (System.currentTimeMillis() - lastBeacon >= 1800) {
                                    try {
                                        val beacon = JSONObject().put("service", "nearlink-phone").put("deviceId", phoneId).put("name", currentDeviceName()).put("port", 51463).put("transferVersion", 2).put("fingerprint", phoneTlsIdentity.fingerprint).toString().toByteArray(Charsets.UTF_8)
                                        targets.forEach { target -> socket.send(DatagramPacket(beacon, beacon.size, target)) }
                                        lastBeacon = System.currentTimeMillis()
                                    } catch (_: Exception) { }
                                }
                                // The visible scan ends after a short interval, but
                                // passive beacon reception continues so paired peers
                                // can publish their new address after Wi-Fi roaming.
                                receivers.forEach { listener ->
                                    try {
                                        val bytes = ByteArray(2048)
                                        val packet = DatagramPacket(bytes, bytes.size)
                                        listener.receive(packet)
                                        handleDiscoveryPacket(packet)
                                    } catch (_: java.net.SocketTimeoutException) { }
                                }
                                handler.post {
                                    val cutoff = System.currentTimeMillis() - 7000
                                    val removedPhones = nearbyPhones.entries.removeIf { it.value.lastSeen < cutoff }
                                    val removedDesktops = nearbyDesktops.entries.removeIf { (id, peer) ->
                                        NearbyRouteFreshness.shouldPrune(peer.lastSeen, cutoff,
                                            devices.any { it.deviceId == id })
                                    }
                                    val removed = removedPhones || removedDesktops
                                    if (removed && (page == "连接" || selectedPhoneId?.let { !nearbyPhones.containsKey(it) } == true)) render()
                                    if (removed) updateStatus()
                                }
                            }
                            receivers.forEach { try { it.leaveGroup(group) } catch (_: Exception) { } }
                            }
                        }
                    } catch (error: Exception) {
                        if (!destroyed && networkGeneration == discoveryNetworkGeneration)
                            Log.w("NearlinkDiscovery", "LAN discovery socket will be reopened", error)
                    } finally {
                        activeDiscoverySockets = emptyList()
                    }
                    if (!destroyed && !Thread.currentThread().isInterrupted) {
                        try { Thread.sleep(750) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                }
            }.apply { name = "Nearlink LAN discovery"; isDaemon = true; start() }
        } catch (_: Exception) { }
    }

    private fun handleDiscoveryPacket(packet: DatagramPacket) {
        val beacon = try { JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8)) } catch (_: Exception) { return }
        if (beacon.optString("service") == "nearlink-phone") {
            val id = beacon.optString("deviceId")
            val name = beacon.optString("name", "Nearby phone")
            val port = beacon.optInt("port", 51463)
            if (id.isBlank() || id == phoneId || port !in 1..65535) return
            val fingerprint = beacon.optString("fingerprint")
            if (fingerprint.length != 64 || !fingerprint.all { it.digitToIntOrNull(16) != null }) return
            val peer = NearbyPhone(id, name, packet.address.hostAddress.orEmpty(), port, System.currentTimeMillis(),
                discoveryNetworkGeneration, beacon.optInt("transferVersion", 1), fingerprint.uppercase())
            handler.post {
                val old = nearbyPhones[id]
                nearbyPhones[id] = peer
                if (old == null || old.name != name || old.address != peer.address) {
                    if (page == "连接" || (page == "传输" && selectedPhoneId == id)) render()
                }
            }
            return
        }
        if (beacon.optString("service") != "nearlink") return
        val id = beacon.optString("deviceId")
        val url = beacon.optString("baseUrl")
        val uri = try { URI(url) } catch (_: Exception) { null }
        val fingerprint = beacon.optString("fingerprint")
        if (id.isBlank() || id == phoneId || uri == null || uri.scheme != "https" || uri.host.isNullOrBlank() || uri.port !in 1..65535 ||
            fingerprint.length != 64 || !fingerprint.all { it.digitToIntOrNull(16) != null }) return
        handler.post {
            val nearby = NearbyDesktop(id, beacon.optString("name", "Nearlink 电脑"), url.trimEnd('/'),
                System.currentTimeMillis(), discoveryNetworkGeneration, fingerprint.uppercase())
            val oldNearby = nearbyDesktops.put(id, nearby)
            val desktopChanged = oldNearby == null || oldNearby.name != nearby.name || oldNearby.url != nearby.url
            val index = devices.indexOfFirst { it.deviceId == id }
            if (index >= 0 && devices[index].fingerprint.isNotBlank() && devices[index].fingerprint != nearby.fingerprint) {
                sockets.remove(devices[index].url)?.close(1000, "certificate changed")
                main { toast("${nearby.name} 的安全身份已变化，请移除后重新配对") }
            } else if (index >= 0 && devices[index].fingerprint.isNotBlank() && (devices[index].url != nearby.url || devices[index].name != nearby.name)) {
                val old = devices[index]
                if (old.url != nearby.url) sockets.remove(old.url)?.close(1000, "address changed")
                val updated = old.copy(url = nearby.url, name = nearby.name)
                devices[index] = updated
                saveDevices()
                if (old.url != nearby.url) connectOne(updated)
            }
            if (desktopChanged && page == "连接") render()
            updateStatus()
        }
    }

    private fun startPhoneServer() {
        if (phoneServerThread?.isAlive == true) return
        phoneServerThread = Thread({
            var retryDelayMillis = 500L
            while (!destroyed && !Thread.currentThread().isInterrupted) {
                var server: ServerSocket? = null
                try {
                    val tlsSocketFactory = phoneTlsIdentity.serverContext().socketFactory
                    server = ServerSocket(51463, 16, InetAddress.getByName("0.0.0.0"))
                    phoneServer = server
                    Log.i("NearlinkPhoneServer", "Phone-to-phone transfer server listening on port 51463")
                    while (!destroyed && !Thread.currentThread().isInterrupted) {
                        val rawClient = server.accept()
                        val client = try {
                            (tlsSocketFactory.createSocket(rawClient, rawClient.inetAddress.hostAddress, rawClient.port, true) as SSLSocket).apply {
                                useClientMode = false
                                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                            }
                        } catch (error: Exception) {
                            try { rawClient.close() } catch (_: Exception) { }
                            throw error
                        }
                        retryDelayMillis = 500L
                        activePhoneServerClients.add(client)
                        try {
                            phoneServerExecutor.execute {
                                try { handlePhoneClient(client) }
                                catch (error: Exception) {
                                    Log.w("NearlinkPhoneServer", "Rejected phone transfer connection", error)
                                }
                                finally { activePhoneServerClients.remove(client) }
                            }
                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                            activePhoneServerClients.remove(client)
                            try { client.close() } catch (_: Exception) { }
                        }
                    }
                } catch (error: Exception) {
                    if (destroyed || Thread.currentThread().isInterrupted) break
                    Log.w("NearlinkPhoneServer", "Phone-to-phone server stopped; retrying", error)
                } finally {
                    if (phoneServer === server) phoneServer = null
                    try { server?.close() } catch (_: Exception) { }
                }
                if (!destroyed && !Thread.currentThread().isInterrupted) {
                    try { Thread.sleep(retryDelayMillis) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                    retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(30_000L)
                }
            }
        }, "Nearlink phone direct server").apply { isDaemon = true; start() }
    }

    private fun handlePhoneClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 120000
            (client as? SSLSocket)?.startHandshake()
            val input = DataInputStream(client.getInputStream()); val output = DataOutputStream(client.getOutputStream())
            try {
            val header = PhoneSocketFrame.readFrame(input)
                val fromId = header.optString("fromId"); val toId = header.optString("toId")
                val known = nearbyPhones[fromId]
                if (toId != phoneId || known == null || known.address != client.inetAddress.hostAddress) throw java.io.IOException("设备身份不匹配")
                val kind = header.optString("type")
                val storedFingerprint = trustedPhoneFingerprint(fromId)
                if (storedFingerprint != null && !storedFingerprint.equals(known.fingerprint, ignoreCase = true))
                    throw java.io.IOException("设备安全身份已变化，请重新配对")
                if (kind != "pair" && (storedFingerprint.isNullOrBlank() || !isPhoneTrusted(fromId)))
                    throw java.io.IOException("设备尚未配对")
                val storedPairKey = trustedPhonePairKey(fromId)
                if (kind == "pair") {
                    val offeredKey = header.optString("pairKey")
                    if (!offeredKey.matches(Regex("[A-Za-z0-9_-]{40,48}"))) throw java.io.IOException("配对密钥无效")
                    if (storedPairKey != null && storedPairKey != offeredKey) throw java.io.IOException("设备已配对，请先移除后再重新配对")
                } else if (storedPairKey.isNullOrBlank() || header.optString("pairAuth") != storedPairKey) {
                    throw java.io.IOException("设备配对凭据无效")
                }
                if (!approvePhonePeer(known)) throw java.io.IOException("未获准连接")
                if (kind == "pair") {
                    saveTrustedPhoneFingerprint(fromId, known.fingerprint)
                    saveTrustedPhonePairKey(fromId, header.getString("pairKey"))
                }
                val timeoutSize = if (kind == "file-chunk") header.optLong("chunkSize", 0L) else header.optLong("size", 0L)
                client.soTimeout = phonePacketTimeoutMillis(kind, timeoutSize).toInt()
                if (kind == "pair") {
                    PhoneSocketFrame.writeFrame(output, JSONObject().put("ok", true)); output.flush()
                    main { if (page == "连接" || (page == "传输" && selectedPhoneId == fromId)) render() }
                    return@use
                }
                if (kind.startsWith("file-") && kind != "file") {
                    val ack = phoneSocketTransferProtocol.handle(header, input, fromId, known.name)
                    PhoneSocketFrame.writeFrame(output, ack); output.flush()
                    return@use
                }
                val record: JSONObject
                if (kind == "message") {
                    val text = header.optString("text").take(10000)
                    if (text.isBlank()) throw java.io.IOException("消息为空")
                    record = JSONObject().put("id", header.optString("id", UUID.randomUUID().toString())).put("kind", "message").put("from", known.name).put("fromId", fromId).put("text", text).put("time", header.optLong("time", System.currentTimeMillis())).put("outgoing", false)
                } else if (kind == "file") {
                    val size = header.optLong("size", -1)
                    if (size !in 0..(1024L * 1024 * 1024)) throw java.io.IOException("文件大小无效")
                    val expectedHash = header.optString("sha256").trim()
                    if (expectedHash.isNotEmpty() && !expectedHash.matches(Regex("[a-fA-F0-9]{64}")))
                        throw java.io.IOException("文件校验值无效")
                    val digest = if (expectedHash.isNotEmpty()) java.security.MessageDigest.getInstance("SHA-256") else null
                    val displayName = File(header.optString("name", "文件")).name.take(180).ifBlank { "文件" }
                    val directory = File(filesDir, "phone-transfers").apply { mkdirs() }
                    val target = File(directory, "${System.currentTimeMillis()}-${UUID.randomUUID()}-$displayName")
                    try {
                        FileOutputStream(target).use { out ->
                            val buffer = ByteArray(64 * 1024); var remaining = size
                            while (remaining > 0) {
                                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (n < 0) throw java.io.IOException("文件传输中断")
                                out.write(buffer, 0, n)
                                digest?.update(buffer, 0, n)
                                remaining -= n
                            }
                            out.fd.sync()
                        }
                        if (digest != null) {
                            val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            if (!actualHash.equals(expectedHash, ignoreCase = true))
                                throw java.io.IOException("文件完整性校验失败，未保存文件")
                        }
                    } catch (error: Exception) {
                        target.delete()
                        throw error
                    }
                    record = JSONObject().put("id", header.optString("id", UUID.randomUUID().toString())).put("kind", "file").put("from", known.name).put("fromId", fromId).put("name", displayName).put("contentType", header.optString("contentType", "application/octet-stream")).put("size", size).put("path", target.absolutePath).put("time", header.optLong("time", System.currentTimeMillis())).put("outgoing", false)
                } else throw java.io.IOException("不支持的传输类型")
                val isNewRecord = appendPhoneHistory(fromId, record, durable = true)
                if (kind == "message" && isNewRecord) notifyReceivedMessage(known.name, record.optString("text"), record.optString("id"), phonePeerId = fromId)
                PhoneSocketFrame.writeFrame(output, JSONObject().put("ok", true)); output.flush()
                main { if (page == "连接" || (page == "传输" && selectedPhoneId == fromId)) render() }
            } catch (e: Exception) {
                try { PhoneSocketFrame.writeFrame(output, JSONObject().put("ok", false).put("error", e.message ?: "接收失败")); output.flush() } catch (_: Exception) { }
            }
        }
    }

    private fun removeInvalidPhoneFileHistory(transfer: PhoneTransferStore.Transfer) {
        val history = phoneHistories[transfer.senderId] ?: return
        val removed = synchronized(history) {
            history.removeAll { item -> item.optString("kind") == "file" && item.optString("id") == transfer.id }
        }
        if (removed) savePhoneHistories(durable = true)
    }

    private fun appendPhoneHistory(peerId: String, item: JSONObject, durable: Boolean = false): Boolean {
        val list = phoneHistories.getOrPut(peerId) { mutableListOf() }
        val added = synchronized(list) {
            if (list.any { it.optString("id") == item.optString("id") }) false
            else { list.add(item); while (list.size > 400) list.removeAt(0); true }
        }
        savePhoneHistories(durable)
        return added
    }

    private fun loadPhoneHistories() {
        try {
            val saved = JSONArray(getSharedPreferences("nearlink", MODE_PRIVATE).getString("phoneHistories", "{}") ?: "{}")
            for (i in 0 until saved.length()) { val o = saved.getJSONObject(i); val arr = o.optJSONArray("items") ?: continue; val list = mutableListOf<JSONObject>(); for (j in 0 until arr.length()) list.add(arr.getJSONObject(j)); phoneHistories[o.getString("peerId")] = list }
        } catch (_: Exception) { }
    }

    private fun savePhoneHistories(durable: Boolean = false) = synchronized(phoneHistoryPersistenceLock) {
        // Serialize snapshot creation and persistence together. Otherwise an older
        // snapshot built by a concurrent receive worker could overwrite newer history.
        val saved = JSONArray()
        phoneHistories.forEach { (peerId, items) ->
            val arr = JSONArray()
            synchronized(items) { items.forEach { arr.put(it) } }
            saved.put(JSONObject().put("peerId", peerId).put("items", arr))
        }
        val editor = getSharedPreferences("nearlink", MODE_PRIVATE).edit().putString("phoneHistories", saved.toString())
        if (durable) {
            if (!editor.commit()) throw java.io.IOException("无法持久化传输历史")
        } else editor.apply()
    }

    private fun reconnect(device: Desktop) {
        handler.postDelayed({ if (!destroyed && !isFinishing && devices.any { it.url == device.url } && !sockets.containsKey(device.url)) connectOne(device) }, 2500)
    }

    private fun connectOne(device: Desktop) {
        try {
            if (!device.url.startsWith("https://", ignoreCase = true) || device.fingerprint.length != 64) {
                main { toast("${device.name} 需要重新扫码配对后才能安全连接") }
                return
            }
            // This is a LAN-only WebSocket. Do not let an absent Wi-Fi route
            // silently send the request through the phone's default cellular network.
            val wifiNetwork = activeWifiNetwork ?: run { reconnect(device); return }
            val uri = URI(device.url)
            val builder = HttpUrl.Builder().scheme(uri.scheme).host(uri.host).port(if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80).addPathSegments("ws")
                .addQueryParameter("code", device.code).addQueryParameter("session", device.session).addQueryParameter("name", currentDeviceName()).addQueryParameter("kind", "phone")
        lanHttpClient(network = wifiNetwork, pinnedFingerprint = device.fingerprint).newWebSocket(Request.Builder().url(builder.build()).build(), socketListener(device))
        } catch (_: Exception) { reconnect(device) }
    }

    private fun socketListener(device: Desktop) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets[device.url] = webSocket
                    device.deviceId.takeIf { it.isNotBlank() }?.let {
                        nearbyDesktops[it] = NearbyDesktop(it, device.name, device.url, System.currentTimeMillis(), discoveryNetworkGeneration)
                    }
            refreshIdentity(device)
            main { updateStatus(); render() }
        }
        override fun onMessage(webSocket: WebSocket, text: String) { receive(device, text) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { sockets.remove(device.url, webSocket); main { updateStatus(); render() }; reconnect(device) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { sockets.remove(device.url, webSocket); main { updateStatus(); render() }; reconnect(device) }
    }

    private fun refreshIdentity(device: Desktop) {
        val url = endpoint(device, "/api/target")?.newBuilder()?.addQueryParameter("code", device.code)?.build() ?: return
        lanHttpClient(pinnedFingerprint = device.fingerprint).newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) { }
            override fun onResponse(call: Call, response: Response) { response.use {
                if (!it.isSuccessful) return
                try {
                    val target = JSONObject(it.body?.string().orEmpty())
                    val id = target.optString("deviceId")
                    if (id.isBlank()) return
                    main {
                        val index = devices.indexOfFirst { item -> item.url == device.url && item.code == device.code }
                        if (index >= 0) {
                            val updatedName = target.optString("name", devices[index].name)
                            devices[index] = devices[index].copy(deviceId = id, name = updatedName)
                            nearbyDesktops[id] = NearbyDesktop(id, updatedName, device.url, System.currentTimeMillis(), discoveryNetworkGeneration, device.fingerprint)
                            saveDevices()
                            if (page == "连接") render()
                        }
                    }
                } catch (_: Exception) { }
            } }
        })
    }

    private fun receive(device: Desktop, text: String) {
        try {
            val event = JSONObject(text)
            if (event.optString("type") == "presence") {
                val current = event.optJSONArray("devices")
                val remote = (0 until (current?.length() ?: 0)).asSequence()
                    .map { current!!.getJSONObject(it) }
                    .firstOrNull { it.optString("id") == device.deviceId }
                val updatedName = remote?.optString("name")
                if (!updatedName.isNullOrBlank()) main {
                    val index = devices.indexOfFirst { it.url == device.url && it.code == device.code }
                    if (index >= 0 && devices[index].name != updatedName) {
                        devices[index] = devices[index].copy(name = updatedName)
                        saveDevices()
                        if (page == "连接") render()
                    }
                }
            }
            val list = histories.getOrPut(device.url) { mutableListOf() }
            var incomingMessage: JSONObject? = null
            synchronized(list) {
                when (event.optString("type")) {
                    "history" -> event.optJSONArray("items")?.let { batch -> for (i in 0 until batch.length()) addUnique(list, batch.getJSONObject(i)) }
                    "message", "file" -> event.optJSONObject("item")?.let { item ->
                        val isNew = list.none { it.optString("id") == item.optString("id") }
                        addUnique(list, item)
                        val fromId = item.optString("fromId")
                        val isOwnMessage = fromId == phoneId
                        if (event.optString("type") == "message" && isNew && !isOwnMessage) incomingMessage = JSONObject(item.toString())
                    }
                }
            }
            incomingMessage?.let { notifyReceivedMessage(it.optString("from", device.name), it.optString("text"), it.optString("id"), desktopUrl = device.url) }
            main { if (devices.getOrNull(selected)?.url == device.url && page == "传输") render() }
        } catch (_: Exception) { }
    }

    private fun addUnique(list: MutableList<JSONObject>, item: JSONObject) { if (list.none { it.optString("id") == item.optString("id") }) list.add(item) }

    private fun sendMessage(text: String) {
        val clean = text.trim(); if (clean.isEmpty()) return
        val device = devices.getOrNull(selected) ?: return
        val edit = content?.let(::findEditText)
        val base = endpoint(device, "/api/message") ?: return
        val url = base.newBuilder().addQueryParameter("code", device.code).addQueryParameter("from", currentDeviceName()).addQueryParameter("fromId", phoneId).addQueryParameter("session", device.session).build()
        val body = JSONObject().put("text", clean).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        lanHttpClient(pinnedFingerprint = device.fingerprint).newCall(Request.Builder().url(url).post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) { main { toast("发送失败：${e.message}") } }
            override fun onResponse(call: Call, response: Response) { response.use { if (it.isSuccessful) { main { edit?.let { field -> if (field.text?.toString()?.trim() == clean) field.setText("") } } } else main { toast(if (it.code == 403) "消息发送失败（电脑未授权）" else "发送失败 (${it.code})") } } }
        })
    }

    private fun findEditText(view: View): TextInputEditText? {
        if (view is TextInputEditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEditText(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun upload(uri: Uri) {
        val device = devices.getOrNull(selected) ?: return
        val name = queryName(uri) ?: "文件"
        val length = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (length < 0L) { toast("无法读取文件大小，暂时不能发送"); return }
        if (length > 1024L * 1024 * 1024) { toast("单个文件不能超过 1 GB"); return }
        executePhoneTask(onRejected = { toast("后台任务繁忙，请稍后再发送") }) {
            try {
                val sha256 = hashUri(uri, length)
                val journalKey = desktopTransferJournalKey(device, name, length, sha256)
                val outgoing = getOrCreateDesktopTransfer(journalKey)
                val transferId = outgoing.id
                val grant = requestDesktopTransferGrant(device, name, length, transferId)
                uploadResumableFile(device, uri, name, length, transferId, grant, sha256, journalKey, outgoing.reusedJournal)
            }
            catch (error: Exception) {
                Log.w("NearlinkTransfer", "Desktop upload failed for $name", error)
                toast("发送失败：${error.message ?: "网络中断"}")
            }
        }
    }

    private fun hashUri(uri: Uri, expectedSize: Long): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var actualSize = 0L
        contentResolver.openInputStream(uri)?.use { input ->
            val hashBuffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(hashBuffer)
                if (read < 0) break
                actualSize += read
                if (actualSize > expectedSize) throw java.io.IOException("文件发送期间大小发生变化")
                digest.update(hashBuffer, 0, read)
            }
        } ?: throw java.io.IOException("无法读取文件")
        if (actualSize != expectedSize) throw java.io.IOException("文件发送期间大小发生变化")
        return digest.digest().joinToString("") { "%02X".format(it) }
    }

    private fun desktopTransferJournalKey(device: Desktop, name: String, size: Long, sha256: String): String {
        val peerId = device.deviceId.ifBlank { "${device.code}|${device.session}" }
        val identity = "$peerId\n$name\n$size\n$sha256"
        return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun getOrCreateDesktopTransfer(key: String): DesktopOutgoingTransfer = synchronized(desktopTransferJournalLock) {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val journalKey = "desktopTransferJournal"
        val snapshot = readTransferJournal(prefs, journalKey)
        val journal = snapshot.journal
        pruneTransferJournal(journal)
        val raw = journal.opt(key)
        val record = raw as? JSONObject
        val legacyId = raw as? String
        val existingId = record?.optString("id") ?: legacyId.orEmpty()
        if (TransferJournalStore.isValidTransferId(existingId)) {
            journal.put(key, JSONObject().put("id", existingId).put("time", System.currentTimeMillis()))
            if (!commitTransferJournal(prefs, journalKey, snapshot, journal))
                throw java.io.IOException("无法更新传输断点记录")
            return@synchronized DesktopOutgoingTransfer(existingId, reusedJournal = true)
        }
        val transferId = UUID.randomUUID().toString().replace("-", "")
        journal.put(key, JSONObject().put("id", transferId).put("time", System.currentTimeMillis()))
        pruneTransferJournal(journal)
        if (!commitTransferJournal(prefs, journalKey, snapshot, journal))
            throw java.io.IOException("无法保存传输断点记录")
        DesktopOutgoingTransfer(transferId, reusedJournal = false)
    }

    private fun removeDesktopTransfer(key: String, transferId: String): Boolean = synchronized(desktopTransferJournalLock) {
        val prefs = getSharedPreferences("nearlink", MODE_PRIVATE)
        val journalKey = "desktopTransferJournal"
        val snapshot = readTransferJournal(prefs, journalKey)
        val journal = snapshot.journal
        TransferJournalStore.removeIfMatches(journal, key, transferId) { updated ->
            commitTransferJournal(prefs, journalKey, snapshot, JSONObject(updated))
        }
    }

    private fun requestDesktopTransferGrant(device: Desktop, name: String, size: Long, transferId: String): String {
        var lastError: Exception? = null
        val retryBudget = RouteRetryBudget(8, discoveryNetworkGeneration)
        while (true) {
            val generationAtAttemptStart = discoveryNetworkGeneration
            val attempt = retryBudget.beginAttempt(generationAtAttemptStart) ?: break
            var retryAfter: String? = null
            try {
                val wifiNetwork = awaitWifiNetworkForTransfer()
                val approvalBase = endpoint(device, "/api/transfer/request") ?: throw java.io.IOException("电脑地址无效")
                val approvalUrl = approvalBase.newBuilder().addQueryParameter("code", device.code)
                    .addQueryParameter("session", device.session).build()
                val approvalBody = JSONObject().put("sessionId", device.session).put("from", currentDeviceName())
                    .put("name", name).put("size", size).put("transferId", transferId)
                    .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val grant = executeDesktopTransferRequest(
                    Request.Builder().url(approvalUrl).post(approvalBody).build(), wifiNetwork, device.fingerprint
                ).use { response ->
                    if (response.code == 408 || response.code == 429 || response.code >= 500) {
                        lastError = java.io.IOException("接收请求暂时失败 (${response.code})")
                        retryAfter = response.header("Retry-After")
                        null
                    } else if (!response.isSuccessful) {
                        val reason = if (response.code == 403) "电脑暂未接收 $name" else "接收请求失败 (${response.code})"
                        throw DesktopTransferRejectedException(reason)
                    } else {
                        JSONObject(response.body?.string().orEmpty()).let { body ->
                            val ticket = body.optString("ticket")
                            if (ticket.isNotBlank() && body.optString("transferId") == transferId) ticket
                            else throw DesktopTransferRejectedException("电脑返回了无效的接收许可")
                        }
                    }
                }
                if (grant != null) return grant
            } catch (rejected: DesktopTransferRejectedException) {
                throw rejected
            } catch (error: Exception) { lastError = error }
            val generationAfterAttempt = discoveryNetworkGeneration
            retryBudget.observeAfterAttempt(generationAtAttemptStart, generationAfterAttempt)
            if (attempt < 8 || generationAfterAttempt != generationAtAttemptStart)
                sleepForTransferRetry(desktopTransferRetryDelayMillis(attempt, retryAfter), generationAtAttemptStart)
        }
        throw java.io.IOException("无法取得接收设备许可", lastError)
    }

    private fun uploadResumableFile(
        device: Desktop,
        uri: Uri,
        name: String,
        size: Long,
        transferId: String,
        initialTicket: String,
        sha256: String,
        journalKey: String,
        rotateIfAlreadyCompleted: Boolean
    ) {
        val lock = desktopUploadLocks[(journalKey.hashCode() and Int.MAX_VALUE) % desktopUploadLocks.size]
        synchronized(lock) {
            uploadResumableFileLocked(device, uri, name, size, transferId, initialTicket, sha256, journalKey, rotateIfAlreadyCompleted)
        }
    }

    private fun uploadResumableFileLocked(
        device: Desktop,
        uri: Uri,
        name: String,
        size: Long,
        transferId: String,
        initialTicket: String,
        sha256: String,
        journalKey: String,
        rotateIfAlreadyCompleted: Boolean
    ) {
        var ticket = initialTicket
        fun executeTransfer(request: Request): Response =
            executeDesktopTransferRequest(request, awaitWifiNetworkForTransfer(), device.fingerprint)

        fun renewTicket() { ticket = requestDesktopTransferGrant(device, name, size, transferId) }

        fun uploadUrl(action: String, offset: Long? = null): okhttp3.HttpUrl {
            val path = "/api/upload/$transferId/$action"
            val base = endpoint(device, path) ?: throw java.io.IOException("电脑地址无效")
            return base.newBuilder().addQueryParameter("code", device.code)
                .addQueryParameter("session", device.session).addQueryParameter("from", currentDeviceName())
                .addQueryParameter("ticket", ticket).addQueryParameter("name", name)
                .addQueryParameter("size", size.toString()).addQueryParameter("sha256", sha256)
                .apply { if (offset != null) addQueryParameter("offset", offset.toString()) }.build()
        }

        fun status(): Pair<Long, Boolean> {
            var lastError: Exception? = null
            val retryBudget = RouteRetryBudget(8, discoveryNetworkGeneration)
            while (true) {
                val generationAtAttemptStart = discoveryNetworkGeneration
                val attempt = retryBudget.beginAttempt(generationAtAttemptStart) ?: break
                var retryAfter: String? = null
                try {
                    executeTransfer(Request.Builder().url(uploadUrl("status")).header("X-Nearlink-Transfer-Protocol", "2").get().build()).use { response ->
                        if (response.code == 408 || response.code == 429 || response.code >= 500) {
                            lastError = java.io.IOException("断点查询暂时失败 (${response.code})")
                            retryAfter = response.header("Retry-After")
                            return@use
                        }
                        if (response.code == 403) {
                            if (attempt < 8) {
                                renewTicket()
                                lastError = java.io.IOException("连接地址变化，正在续接传输")
                            } else {
                                lastError = java.io.IOException("断点查询许可过期")
                            }
                            return@use
                        }
                        if (!response.isSuccessful) throw DesktopTransferRejectedException("断点查询失败 (${response.code})")
                        verifyTransferProtocol(response)
                        val body = JSONObject(response.body?.string().orEmpty())
                        val offset = body.optLong("offset", -1L)
                        val completed = body.optBoolean("completed", false)
                        if (!TransferOffsetRules.isValidStatus(offset, completed, size))
                            throw DesktopTransferRejectedException("电脑返回了无效的断点状态")
                        return offset to completed
                    }
                } catch (rejected: DesktopTransferRejectedException) {
                    throw rejected
                } catch (error: Exception) {
                    lastError = error
                }
                val generationAfterAttempt = discoveryNetworkGeneration
                retryBudget.observeAfterAttempt(generationAtAttemptStart, generationAfterAttempt)
                if (attempt < 8 || generationAfterAttempt != generationAtAttemptStart)
                    sleepForTransferRetry(desktopTransferRetryDelayMillis(attempt, retryAfter), generationAtAttemptStart)
            }
            throw java.io.IOException("无法读取断点状态", lastError)
        }

        var (offset, completed) = status()
        if (completed) {
            if (rotateIfAlreadyCompleted) {
                if (!removeDesktopTransfer(journalKey, transferId))
                    throw java.io.IOException("上次文件已送达，但无法更新续传记录；请稍后重试")
                val next = getOrCreateDesktopTransfer(journalKey)
                val nextTicket = requestDesktopTransferGrant(device, name, size, next.id)
                uploadResumableFileLocked(device, uri, name, size, next.id, nextTicket, sha256, journalKey,
                    rotateIfAlreadyCompleted = false)
                return
            }
            if (!removeDesktopTransfer(journalKey, transferId))
                throw java.io.IOException("文件已送达，但无法清除本地续传记录；请稍后重试")
            return
        }
            if (offset !in 0..size) throw DesktopTransferRejectedException("电脑返回的断点位置无效")
        var stream = contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法读取文件")
        fun seekTo(target: Long) {
            stream.close()
            stream = contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法重新打开文件")
            var skipped = 0L
            while (skipped < target) {
                val n = stream.skip(target - skipped)
                if (n > 0) skipped += n else {
                    if (stream.read() < 0) throw java.io.IOException("文件读取位置无效")
                    skipped++
                }
            }
        }
        try {
            seekTo(offset)

            val buffer = ByteArray(4 * 1024 * 1024)
            while (offset < size) {
                val chunkStart = offset
                val count = minOf(buffer.size.toLong(), size - offset).toInt()
                val chunkEnd = chunkStart + count.toLong()
                var filled = 0
                while (filled < count) {
                    val n = stream.read(buffer, filled, count - filled)
                    if (n < 0) throw java.io.IOException("文件读取不完整")
                    filled += n
                }

                val chunk = buffer.copyOf(count)
                val sender = ResumableChunkSender(
                    networkGeneration = { discoveryNetworkGeneration },
                    sendChunk = { requestOffset, bytes ->
                        try {
                            val body = bytes.toRequestBody("application/octet-stream".toMediaType())
                            executeTransfer(Request.Builder().url(uploadUrl("chunk", requestOffset))
                                .header("X-Nearlink-Transfer-Protocol", "2").put(body).build()).use { response ->
                                if (response.code == 403) {
                                    renewTicket()
                                    throw java.io.IOException("连接地址变化，正在续接传输")
                                }
                                if (response.code == 408 || response.code == 429 || response.code >= 500)
                                    throw RetryableTransferException("临时传输错误 (${response.code})", response.header("Retry-After"))
                                if (!response.isSuccessful) throw DesktopTransferRejectedException("发送失败 (${response.code})")
                                verifyTransferProtocol(response)
                                JSONObject(response.body?.string().orEmpty()).optLong("offset", -1L)
                            }
                        } catch (rejected: DesktopTransferRejectedException) {
                            throw rejected
                        }
                    },
                    queryStatus = {
                        val state = status()
                        ResumableChunkSender.Status(state.first, state.second)
                    },
                    ensureActive = { ensurePhoneTransferActive(null) },
                    isPermanentFailure = { it is PermanentTransferException || it is InvalidChunkStatusException },
                    retryDelayMillis = { attempt, error ->
                        desktopTransferRetryDelayMillis(attempt, (error as? RetryableTransferException)?.retryAfter)
                    },
                    waitBeforeRetry = ::sleepForTransferRetry
                )
                val sent = sender.send(chunkStart, chunk)
                if (sent.completed) {
                    if (!removeDesktopTransfer(journalKey, transferId))
                        throw java.io.IOException("文件已送达，但无法清除本地续传记录；请稍后重试")
                    return
                }
                offset = sent.offset
                if (offset != chunkEnd) seekTo(offset)
            }
        } finally {
            try { stream.close() } catch (_: Exception) { }
        }

        if (!hashUri(uri, size).equals(sha256, ignoreCase = true)) {
            throw DesktopTransferRejectedException("发送期间文件内容发生变化；接收端未提交文件")
        }

        var lastError: Exception? = null
        val commitRetryBudget = RouteRetryBudget(8, discoveryNetworkGeneration)
        while (true) {
            val generationAtAttemptStart = discoveryNetworkGeneration
            val attempt = commitRetryBudget.beginAttempt(generationAtAttemptStart) ?: break
            var completed = false
            var retryAfter: String? = null
            try {
                executeTransfer(Request.Builder().url(uploadUrl("complete")).header("X-Nearlink-Transfer-Protocol", "2").post(ByteArray(0).toRequestBody()).build()).use { response ->
                    if (response.code == 403) { renewTicket(); throw java.io.IOException("连接地址变化，正在续接传输") }
                    if (response.code == 408 || response.code == 429 || response.code >= 500) {
                        lastError = java.io.IOException("文件提交暂时失败 (${response.code})")
                        retryAfter = response.header("Retry-After")
                    } else {
                        if (!response.isSuccessful) throw DesktopTransferRejectedException("文件校验或保存失败 (${response.code})")
                        verifyTransferProtocol(response)
                        completed = true
                    }
                }
                if (completed) {
                    if (!removeDesktopTransfer(journalKey, transferId))
                        throw java.io.IOException("文件已送达，但无法清除本地续传记录；请稍后重试")
                    return
                }
            } catch (rejected: DesktopTransferRejectedException) {
                throw rejected
            } catch (error: Exception) {
                lastError = error
            }
            val generationAfterAttempt = discoveryNetworkGeneration
            commitRetryBudget.observeAfterAttempt(generationAtAttemptStart, generationAfterAttempt)
            if (attempt < 8 || generationAfterAttempt != generationAtAttemptStart)
                sleepForTransferRetry(desktopTransferRetryDelayMillis(attempt, retryAfter), generationAtAttemptStart)
        }
        throw java.io.IOException("文件入库未确认", lastError)
    }

    private fun verifyTransferProtocol(response: Response) {
        val version = response.header("X-Nearlink-Transfer-Protocol")
        if (version != null && version != "2") throw DesktopTransferRejectedException("电脑使用了不兼容的传输协议版本")
    }

    private fun desktopTransferRetryDelayMillis(attempt: Int, retryAfter: String? = null): Long {
        val retryValue = retryAfter?.trim()
        val requestedDelay = retryValue?.toLongOrNull()?.coerceIn(1L, 10L)?.times(1000L)
            ?: retryValue?.let {
                try {
                    val retryAt = java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    java.time.Duration.between(java.time.Instant.now(), retryAt.toInstant()).toMillis()
                } catch (_: Exception) { null }
            }
        val serverDelay = requestedDelay?.coerceIn(250L, 10_000L)
        val backoff = serverDelay ?: minOf(15_000L, 500L shl (attempt - 1))
        return backoff + java.util.concurrent.ThreadLocalRandom.current().nextLong(400L)
    }

    private fun loadPreview(device: Desktop, item: JSONObject, view: ImageView) {
        val base = endpoint(device, "/api/preview/${encode(item.optString("id"))}") ?: return
        val url = base.newBuilder().addQueryParameter("code", device.code).addQueryParameter("session", device.session).build()
        lanHttpClient(pinnedFingerprint = device.fingerprint).newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {}
            override fun onResponse(call: Call, response: Response) { response.use { if (it.isSuccessful) { val bitmap = it.body?.byteStream()?.use { input -> BitmapFactory.decodeStream(input) }; if (bitmap != null) main { view.setImageBitmap(bitmap); view.alpha = 0f; view.animate().alpha(1f).setDuration(180).start() } } } }
        })
    }

    private fun download(item: JSONObject, destination: Uri) {
        if (item.has("path")) {
            val source = File(item.optString("path"))
            executePhoneTask(onRejected = { toast("后台任务繁忙，暂时无法保存文件") }) {
                try {
                    if (!source.isFile) throw java.io.IOException("接收的文件已不存在")
                    FileInputStream(source).use { input -> contentResolver.openOutputStream(destination)?.use { output -> input.copyTo(output, 128 * 1024) } ?: throw java.io.IOException("无法写入目标位置") }
                } catch (e: Exception) { toast("保存失败：${e.message}") }
            }
            return
        }
        val device = devices.getOrNull(selected) ?: return
        val fileId = item.optString("id")
        val fileName = item.optString("name", "Nearlink 文件")
        val peerId = device.deviceId.ifBlank { "${device.code}|${device.session}" }
        val resumeIdentity = "$peerId\n${device.session}\n$fileId\n${item.optLong("size", -1)}"
        fun fileUrl(base: HttpUrl): String {
            return base.newBuilder()
                .addQueryParameter("code", device.code).addQueryParameter("name", fileName)
                .addQueryParameter("session", device.session).build().toString()
        }
        val currentBase = endpoint(device, "/api/file/${encode(fileId)}") ?: return
        val storedBase = runCatching {
            val uri = URI(device.url)
            HttpUrl.Builder().scheme(uri.scheme).host(uri.host)
                .port(if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80)
                .encodedPath("/api/file/${encode(fileId)}").build()
        }.getOrNull()
        val legacyUrls = buildList {
            add(fileUrl(currentBase))
            storedBase?.let { add(fileUrl(it)) }
        }
        executePhoneTask(onRejected = { toast("后台任务繁忙，暂时无法下载文件") }) {
            try {
                ResumableDownload.download(
                    clientProvider = { lanHttpClient(45, awaitWifiNetworkForTransfer(), device.fingerprint) },
                    urlProvider = {
                        val current = endpoint(device, "/api/file/${encode(fileId)}")
                            ?: throw java.io.IOException("无法解析接收设备地址")
                        fileUrl(current)
                    },
                    resumeIdentity = resumeIdentity,
                    legacyUrls = legacyUrls,
                    storageDirectory = File(filesDir, "nearlink-downloads"),
                    expectedSize = item.optLong("size", -1),
                    openDestination = { contentResolver.openOutputStream(destination, "wt") ?: throw java.io.IOException("无法写入目标位置") },
                    activeCalls = activeDesktopTransferCalls,
                    networkGeneration = { discoveryNetworkGeneration },
                    rollbackDestination = {
                        val deleted = runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, destination) }
                            .getOrDefault(false)
                        if (!deleted) contentResolver.delete(destination, null, null)
                    }
                )
                toast("文件已保存")
            } catch (e: Exception) { toast("保存失败：${e.message}") }
        }
    }

    private fun addDesktopFromLink(link: String) {
        try {
            val uri = URI(link.trim())
            val query = uri.rawQuery.orEmpty().split('&').mapNotNull { part -> val p = part.split('=', limit = 2); if (p.size == 2) URLDecoder.decode(p[0], "UTF-8") to URLDecoder.decode(p[1], "UTF-8") else null }.toMap()
            val code = query["code"] ?: throw IllegalArgumentException("链接中没有配对码")
            if (uri.scheme != "https" || uri.host.isNullOrBlank()) throw IllegalArgumentException("请使用新版 Nearlink 的安全配对二维码")
            val fingerprint = query["fingerprint"].orEmpty().uppercase()
            if (fingerprint.length != 64 || !fingerprint.all { it.digitToIntOrNull(16) != null })
                throw IllegalArgumentException("二维码缺少设备安全指纹，请更新电脑端后重新扫码")
            val baseUrl = "${uri.scheme}://${uri.authority}"
            val existing = devices.indexOfFirst { it.url == baseUrl && it.code == code }
            if (existing >= 0) {
                if (devices[existing].fingerprint.isNotBlank() && !devices[existing].fingerprint.equals(fingerprint, ignoreCase = true))
                    throw IllegalArgumentException("电脑安全身份已变化，请先移除旧设备再重新配对")
                devices[existing] = devices[existing].copy(fingerprint = fingerprint)
                saveDevices()
                selected = existing
                page = "传输"
                if (!sockets.containsKey(devices[existing].url)) connectOne(devices[existing])
                saveDevices()
                render()
                toast("正在连接 ${devices[existing].name}")
                return
            }

            val desktop = Desktop(baseUrl, code, "Nearlink 电脑 ${uri.host}", UUID.randomUUID().toString(), query["deviceId"].orEmpty(), fingerprint)
            devices.add(desktop)
            selected = devices.lastIndex
            saveDevices()
            page = "传输"
            render()
            connectOne(desktop)
            toast("已添加设备，正在连接")
        } catch (e: Exception) { toast(e.message ?: "二维码内容无效") }
    }

    private fun confirmRemove(index: Int) {
        AlertDialog.Builder(this).setTitle("移除电脑？").setMessage("${devices[index].name} 将从本机列表移除。").setNegativeButton("取消", null).setPositiveButton("移除") { _, _ ->
            val removed = devices.removeAt(index); sockets.remove(removed.url)?.close(1000, "removed"); histories.remove(removed.url); selected = if (devices.isEmpty()) 0 else selected.coerceAtMost(devices.lastIndex); saveDevices(); render(); updateStatus()
        }.show()
    }

    private fun endpoint(device: Desktop, path: String): HttpUrl? = try {
        val discoveredPeer = device.deviceId.takeIf(String::isNotBlank)?.let(nearbyDesktops::get)
        val discoveredUrl = when {
            discoveredPeer == null -> device.url
            NearbyRouteFreshness.isCurrent(discoveredPeer.routeGeneration, discoveredPeer.lastSeen,
                discoveryNetworkGeneration, System.currentTimeMillis()) -> discoveredPeer.url
            else -> throw java.io.IOException("正在重新搜索附近的电脑")
        }
        val uri = URI(discoveredUrl)
        if (uri.scheme != "https" || device.fingerprint.length != 64) throw java.io.IOException("设备没有经过配对确认的 HTTPS 身份，请重新扫码配对")
        HttpUrl.Builder().scheme(uri.scheme).host(uri.host)
            .port(if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80)
            .encodedPath(path).build()
    } catch (_: Exception) { null }
    private fun queryName(uri: Uri): String? = contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null }
    private fun loadDevices() { val raw = getSharedPreferences("nearlink", MODE_PRIVATE).getString("devices", "[]") ?: "[]"; try { val arr = JSONArray(raw); for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); val oldUrl = o.getString("url"); val parsed = URI(oldUrl); val url = if (parsed.port > 0 && parsed.port != 51461) "${parsed.scheme}://${parsed.host}:51461" else oldUrl.trimEnd('/'); devices.add(Desktop(url, o.getString("code"), o.getString("name"), o.optString("session").ifBlank { UUID.randomUUID().toString() }, o.optString("deviceId"), o.optString("fingerprint").uppercase())) }; selected = getSharedPreferences("nearlink", MODE_PRIVATE).getInt("selected", 0).coerceIn(0, (devices.size - 1).coerceAtLeast(0)); saveDevices() } catch (_: Exception) { devices.clear() } }
    private fun currentDeviceName(): String = getSharedPreferences("nearlink", MODE_PRIVATE)
        .getString("deviceName", null)?.trim()?.takeIf(String::isNotBlank)
        ?: android.os.Build.MODEL.takeIf(String::isNotBlank)?.take(32)
        ?: "Android 手机"
    private fun saveDevices() { val arr = JSONArray(); devices.forEach { arr.put(JSONObject().put("url", it.url).put("code", it.code).put("name", it.name).put("session", it.session).put("deviceId", it.deviceId).put("fingerprint", it.fingerprint)) }; getSharedPreferences("nearlink", MODE_PRIVATE).edit().putString("devices", arr.toString()).putInt("selected", selected).apply() }
    private fun updateStatus() {
        val online = sockets.size
        val pairedIds = devices.mapNotNull { it.deviceId.takeIf(String::isNotBlank) }.toSet()
        val discovered = nearbyDesktops.keys.count { it !in pairedIds } + nearbyPhones.keys.count { it != phoneId }
        main { statusText?.text = when {
            online + discovered > 0 -> "${online + discovered} 台设备在线 · 局域网直连"
            devices.isEmpty() -> "正在扫描附近设备"
            else -> "设备离线 · 正在尝试重连"
        } }
    }
    private fun sectionHeader(parent: LinearLayout, title: String, subtitle: String) { parent.addView(label(title, 21, primaryText, true).apply { setPadding(0, dp(12), 0, dp(3)) }); parent.addView(label(subtitle, 13, secondaryText).apply { setPadding(0, 0, 0, dp(14)) }) }
    private fun card(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16)); background = android.graphics.drawable.GradientDrawable().apply { setColor(cardBackground); cornerRadius = dp(18).toFloat(); setStroke(dp(1), outline) } }
    private fun fileIcon(fileName: String): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_file)
        imageTintList = android.content.res.ColorStateList.valueOf(if (darkMode) 0xff8ab4ff.toInt() else 0xff245fb8.toInt())
        contentDescription = "文件：$fileName"
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private fun label(text: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply { this.text = text; textSize = size.toFloat(); setTextColor(color); if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private fun marginBottom(value: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(value) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun main(block: () -> Unit) { handler.post(block) }
    private fun toast(text: String) = main { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    private fun executePhoneTask(
        onRejected: () -> Unit = { toast("后台任务繁忙，请稍后再试") },
        task: () -> Unit
    ) {
        try {
            phoneTransferExecutor.execute { task() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            onRejected()
        }
    }
    private fun formatSize(size: Long): String = when { size < 1024 -> "$size B"; size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0); size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / (1024.0 * 1024)); else -> "%.2f GB".format(size / (1024.0 * 1024 * 1024)) }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

private class NearbyRadarView(
    context: android.content.Context,
    private val darkMode: Boolean,
    private val devices: List<RadarDevice>,
    private val onDeviceClick: (RadarDevice) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private var scanPhase = 0f
    private var scanAnimator: ValueAnimator? = null
    private var isScanning = false
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkMode) 0xff354153.toInt() else 0xffd9e0e9.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkMode) 0xff82aaff.toInt() else 0xff4778ce.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkMode) 0xffa9c5ff.toInt() else 0xff4778ce.toInt()
        style = Paint.Style.FILL
    }
    private val centerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkMode) 0xff263b60.toInt() else 0xffe7efff.toInt()
        style = Paint.Style.FILL
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkMode) 0xff82aaff.toInt() else 0xff4778ce.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setScanning(isScanning)
    }

    override fun onDetachedFromWindow() {
        scanAnimator?.cancel()
        scanAnimator = null
        super.onDetachedFromWindow()
    }

    fun setScanning(scanning: Boolean) {
        isScanning = scanning
        if (!scanning) {
            scanAnimator?.cancel()
            scanAnimator = null
        } else if (isAttachedToWindow && scanAnimator == null && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled())) {
            scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1900L
                repeatCount = ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { scanPhase = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        invalidate()
    }

    private fun deviceCenters(cx: Float, cy: Float, maxRadius: Float): List<Pair<Float, Float>> {
        if (devices.isEmpty()) return emptyList()
        val slotsPerRing = 6
        return devices.indices.map { index ->
            val ring = index / slotsPerRing
            val slot = index % slotsPerRing
            val countOnRing = minOf(slotsPerRing, devices.size - ring * slotsPerRing)
            val angle = Math.toRadians((-90.0 + slot * (360.0 / countOnRing)))
            val radius = maxRadius * (if (ring == 0) .80f else .96f - (ring - 1) * .12f)
            (cx + kotlin.math.cos(angle).toFloat() * radius) to (cy + kotlin.math.sin(angle).toFloat() * radius)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val cx = width / 2f
            val cy = height * .50f
            val maxRadius = minOf(width * .39f, height * .39f)
            val hitRadius = 25f * density
            val centers = deviceCenters(cx, cy, maxRadius)
            val index = centers.indices.firstOrNull { i ->
                val dx = event.x - centers[i].first
                val dy = event.y - centers[i].second
                dx * dx + dy * dy <= hitRadius * hitRadius
            }
            if (index != null) {
                performClick()
                onDeviceClick(devices[index])
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height * .50f
        val maxRadius = minOf(width * .39f, height * .39f)
        if (isScanning) {
            pulsePaint.alpha = ((1f - scanPhase) * 150f).toInt().coerceIn(0, 150)
            canvas.drawCircle(cx, cy, maxRadius * (.12f + .88f * scanPhase), pulsePaint)
            pulsePaint.alpha = 255
        }
        listOf(1f, .73f, .46f).forEach { scale ->
            canvas.drawCircle(cx, cy, maxRadius * scale, ringPaint)
        }
        // Keep the backing disk larger than the outer radio wave so no arc
        // appears to escape the blue center during the scan animation.
        canvas.drawCircle(cx, cy, 32f * density, centerFill)
        // Shift the top-heavy Wi-Fi mark down so its visual bounds are centered
        // within the backing disk, rather than centering only its arc circles.
        val logoCy = cy + 11f * density
        // Three open radio waves and a center point form a simple discovery beacon.
        listOf(13f, 20f, 27f).forEach { radius ->
            val r = radius * density
            canvas.drawArc(cx - r, logoCy - r, cx + r, logoCy + r, 218f, 104f, false, accentPaint)
        }
        canvas.drawCircle(cx, logoCy, 3.2f * density, dotPaint)
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; textAlign = Paint.Align.CENTER; textSize = 9f * density; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (darkMode) 0xffd8e0eb.toInt() else 0xff435064.toInt(); textAlign = Paint.Align.CENTER; textSize = 10f * density }
        val statePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (darkMode) 0xffaab5c3.toInt() else 0xff6f7a8b.toInt(); textAlign = Paint.Align.CENTER; textSize = 8f * density }
        deviceCenters(cx, cy, maxRadius).forEachIndexed { index, (x, y) ->
            val device = devices[index]
            val nodeRadius = 16f * density
            val nodeColor = when {
                device.pending -> if (darkMode) 0xff755a2d.toInt() else 0xffffedc2.toInt()
                device.paired -> if (darkMode) 0xff2b4775.toInt() else 0xffe5efff.toInt()
                else -> if (darkMode) 0xff303a48.toInt() else 0xffffffff.toInt()
            }
            val nodeStroke = when {
                device.pending -> 0xffd49a35.toInt()
                device.paired -> if (darkMode) 0xff82aaff.toInt() else 0xff4778ce.toInt()
                else -> if (darkMode) 0xff586474.toInt() else 0xffaeb8c5.toInt()
            }
            canvas.drawCircle(x, y, nodeRadius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = nodeColor; style = Paint.Style.FILL })
            canvas.drawCircle(x, y, nodeRadius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = nodeStroke; style = Paint.Style.STROKE; strokeWidth = 1.4f * density })
            iconPaint.color = if (device.pending) 0xff9a6815.toInt() else if (device.paired) (if (darkMode) 0xffc6d9ff.toInt() else 0xff315fa8.toInt()) else secondaryColor()
            canvas.drawText(if (device.isPhone) "手机" else "电脑", x, y + 3.2f * density, iconPaint)
            val name = if (device.name.length > 7) device.name.take(6) + "…" else device.name
            val state = when { device.pending -> "等待确认"; device.paired -> "打开传输"; else -> "申请配对" }
            val isLowerHalf = y > cy + 8f * density
            if (isLowerHalf) {
                canvas.drawText(state, x, y - nodeRadius - 3f * density, statePaint)
                canvas.drawText(name, x, y - nodeRadius - statePaint.textSize - 4f * density, namePaint)
            } else {
                canvas.drawText(name, x, y + nodeRadius + namePaint.textSize + 2f * density, namePaint)
                canvas.drawText(state, x, y + nodeRadius + namePaint.textSize + statePaint.textSize + 3f * density, statePaint)
            }
        }
    }

    private fun secondaryColor() = if (darkMode) 0xffc0cad8.toInt() else 0xff566273.toInt()
}

private class DrawingOverlayView(context: android.content.Context, private val onTap: () -> Unit) : View(context) {
    private data class InkStroke(val points: MutableList<PointF>, val color: Int)
    private val strokes = mutableListOf<InkStroke>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 6f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var active: InkStroke? = null
    private var brushColor = Color.RED
    private var eraserEnabled = false
    private var erasingThisGesture = false
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        strokes.forEach { stroke ->
            paint.color = stroke.color
            val path = Path()
            stroke.points.firstOrNull()?.let { first ->
                path.moveTo(first.x, first.y)
                stroke.points.drop(1).forEach { point -> path.lineTo(point.x, point.y) }
                if (stroke.points.size == 1) canvas.drawCircle(first.x, first.y, paint.strokeWidth / 2, paint)
                else canvas.drawPath(path, paint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; moved = false
                erasingThisGesture = eraserEnabled
                if (erasingThisGesture) eraseAt(event.x, event.y)
                else active = InkStroke(mutableListOf(PointF(event.x, event.y)), brushColor).also(strokes::add)
                invalidate(); return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(event.x - downX) + kotlin.math.abs(event.y - downY) > 18f * resources.displayMetrics.density) moved = true
                if (erasingThisGesture) eraseAt(event.x, event.y)
                else active?.points?.add(PointF(event.x, event.y))
                invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                active?.points?.add(PointF(event.x, event.y)); active = null; invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP && !moved && !erasingThisGesture) onTap()
                erasingThisGesture = false
                return true
            }
        }
        return true
    }

    private fun eraseAt(x: Float, y: Float) {
        val radius = 20f * resources.displayMetrics.density
        val radiusSquared = radius * radius
        val hit = strokes.indices.reversed().firstOrNull { index ->
            val points = strokes[index].points
            if (points.size == 1) {
                val dx = x - points[0].x; val dy = y - points[0].y
                dx * dx + dy * dy <= radiusSquared
            } else {
                (0 until points.lastIndex).any { segment ->
                    val start = points[segment]; val end = points[segment + 1]
                    val dx = end.x - start.x; val dy = end.y - start.y
                    val lengthSquared = dx * dx + dy * dy
                    val amount = if (lengthSquared == 0f) 0f else (((x - start.x) * dx + (y - start.y) * dy) / lengthSquared).coerceIn(0f, 1f)
                    val nearestX = start.x + amount * dx; val nearestY = start.y + amount * dy
                    val distanceX = x - nearestX; val distanceY = y - nearestY
                    distanceX * distanceX + distanceY * distanceY <= radiusSquared
                }
            }
        }
        if (hit != null) strokes.removeAt(hit)
    }

    fun setBrushColor(color: Int) { brushColor = color }
    fun setEraserEnabled(enabled: Boolean) { eraserEnabled = enabled }
    fun isEraserEnabled(): Boolean = eraserEnabled
    fun clear() { strokes.clear(); active = null; invalidate() }
}
