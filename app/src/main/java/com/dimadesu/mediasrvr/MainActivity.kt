package com.dimadesu.mediasrvr


import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isNotEmpty
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.Toast
import android.widget.TextView
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.LinkProperties
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.LinkedList

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            System.loadLibrary("native-lib")
            System.loadLibrary("node")
        }

        private const val TAG = "MediaSrvr"
        private const val STATE_SCROLL_Y = "state_scroll_y"
        private const val STATE_FOLLOWING_BOTTOM = "state_following_bottom"

        @JvmStatic
        external fun startNodeWithArguments(arguments: Array<String>): Int

        /** Launch the Node.js process on a dedicated background thread (called once by coordinator). */
        private fun startNode(targetNodeDir: String) {
            Log.d(TAG, "Starting Node.js process")
            Thread {
                startNodeWithArguments(arrayOf("node", "$targetNodeDir/main.js"))
            }.start()
        }

        private fun startForegroundServiceCompat(appContext: Context) {
            try {
                val svcIntent = Intent(appContext, ForegroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(svcIntent)
                } else {
                    appContext.startService(svcIntent)
                }
            } catch (e: Exception) {
                // Ignore failures starting the service; node can still be started.
                e.printStackTrace()
            }
        }

        private fun wasAPKUpdated(appContext: Context): Boolean {
            val prefs = appContext.getSharedPreferences("NODEJS_MOBILE_PREFS", Context.MODE_PRIVATE)
            val previousLastUpdateTime = prefs.getLong("NODEJS_MOBILE_APK_LastUpdateTime", 0)
            var lastUpdateTime = 1L
            try {
                val packageInfo: PackageInfo? = getPackageInfoCompat(appContext, appContext.packageName)
                if (packageInfo != null) lastUpdateTime = packageInfo.lastUpdateTime
            } catch (e: Exception) {
                e.printStackTrace()
            }
            return lastUpdateTime != previousLastUpdateTime
        }

        private fun saveLastUpdateTime(appContext: Context) {
            var lastUpdateTime = 1L
            try {
                val packageInfo: PackageInfo? = getPackageInfoCompat(appContext, appContext.packageName)
                if (packageInfo != null) lastUpdateTime = packageInfo.lastUpdateTime
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val prefs = appContext.getSharedPreferences("NODEJS_MOBILE_PREFS", Context.MODE_PRIVATE)
            // Use synchronous commit on IO thread so the timestamp is flushed even if the process is hard-killed on Stop
            prefs.edit(commit = true) {
                putLong("NODEJS_MOBILE_APK_LastUpdateTime", lastUpdateTime)
            }
        }

        private fun deleteFolderRecursively(file: File): Boolean {
            try {
                var res = true
                val children = file.listFiles() ?: emptyArray()
                for (childFile in children) {
                    if (childFile.isDirectory) {
                        res = res and deleteFolderRecursively(childFile)
                    } else {
                        res = res and childFile.delete()
                    }
                }
                res = res and file.delete()
                return res
            } catch (e: Exception) {
                e.printStackTrace()
                return false
            }
        }

        private fun copyAssetFolder(assetManager: AssetManager, fromAssetPath: String, toPath: String): Boolean {
            try {
                val files = assetManager.list(fromAssetPath)
                var res = true
                if (files.isNullOrEmpty()) {
                    res = res and copyAsset(assetManager, fromAssetPath, toPath)
                } else {
                    File(toPath).mkdirs()
                    for (file in files) res = res and copyAssetFolder(assetManager, "$fromAssetPath/$file", "$toPath/$file")
                }
                return res
            } catch (e: Exception) {
                e.printStackTrace()
                return false
            }
        }

        private fun copyAsset(assetManager: AssetManager, fromAssetPath: String, toPath: String): Boolean {
            try {
                assetManager.open(fromAssetPath).use { input ->
                    File(toPath).apply { parentFile?.mkdirs(); createNewFile() }
                    FileOutputStream(toPath).use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
                return true
            } catch (e: Exception) {
                e.printStackTrace()
                return false
            }
        }

        // Compatibility helper for fetching PackageInfo without using deprecated overloads
        private fun getPackageInfoCompat(appContext: Context, packageName: String): PackageInfo? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Use the modern API available on API 33+
                    appContext.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    appContext.packageManager.getPackageInfo(packageName, 0)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }

    private val REQ_POST_NOTIFICATIONS = 1001
    private val startupCoordinator = ServerStartupManager.coordinator

    // ViewModels that hold log lines and RTMP URLs across configuration changes
    private lateinit var logViewModel: LogViewModel
    private lateinit var urlViewModel: UrlViewModel
    private lateinit var scrollView: android.widget.ScrollView
    private lateinit var logAdapter: ArrayAdapter<String>
    private lateinit var urlAdapter: UrlAdapter
    private var pendingScrollRestore = false
    private var initialLogsCommitted = false
    private var initialUrlsCommitted = false
    private var savedScrollY = 0
    private var savedFollowingBottom = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var hotspotReceiver: android.content.BroadcastReceiver? = null

    /** Deterministic path to the Node.js project directory. */
    private val nodeDir: String
        get() = applicationContext.filesDir.absolutePath + "/nodejs-project"

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Apply system bar insets as padding so content isn't drawn under the
        // status/navigation bars under enforced edge-to-edge (targetSdk 35+).
        val mainContent = findViewById<android.view.View>(R.id.mainContent)
        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }

        // How to use button
        val btHowToUse = findViewById<Button>(R.id.btHowToUse)
        btHowToUse.setOnClickListener {
            startActivity(Intent(this@MainActivity, HowToUseActivity::class.java))
        }

        // Stop server button
        val btStopServer = findViewById<Button>(R.id.btStopServer)
        btStopServer.isEnabled = startupCoordinator.serverStarted.value
        btStopServer.setOnClickListener {
            if (startupCoordinator.permissionResult == true) {
                val stopIntent = Intent(applicationContext, ForegroundService::class.java).apply {
                    action = ForegroundService.ACTION_STOP
                }
                applicationContext.startService(stopIntent)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }

        // Initialize log UI and ViewModel once in onCreate so state survives config changes
        scrollView = findViewById(R.id.scrollView)
        if (savedInstanceState != null) {
            pendingScrollRestore = true
            savedScrollY = savedInstanceState.getInt(STATE_SCROLL_Y, 0)
            savedFollowingBottom = savedInstanceState.getBoolean(STATE_FOLLOWING_BOTTOM, false)
        }
        val rvLogs = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvLogs)
        val layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        rvLogs.layoutManager = layoutManager
        val logAdapterRv = LogAdapter()
        rvLogs.adapter = logAdapterRv
        logViewModel = androidx.lifecycle.ViewModelProvider(this, androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(application)).get(LogViewModel::class.java)
        logViewModel.lines.observe(this) { newLines ->
            val shouldRestore = pendingScrollRestore
            // Check if ScrollView is at bottom (user is viewing latest logs)
            val atBottom = if (!shouldRestore && scrollView.isNotEmpty()) {
                val child = scrollView.getChildAt(0)
                ScrollStateHelper.isAtBottom(scrollView.scrollY, scrollView.height, child.height)
            } else {
                false
            }

            // Submit the new list via ListAdapter (diff applied on background thread)
            logAdapterRv.submitList(ArrayList(newLines)) {
                if (shouldRestore) {
                    initialLogsCommitted = true
                    tryRestoreScrollPosition()
                } else if (!pendingScrollRestore && newLines.isNotEmpty() && atBottom) {
                    // Auto-scroll only if user was already at the bottom
                    scrollView.post {
                        scrollView.fullScroll(android.view.View.FOCUS_DOWN)
                    }
                }
            }
        }

        // Observe process-scoped startup state so Activity recreation mid-startup stays in sync
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    startupCoordinator.logCleared.collect { cleared ->
                        if (cleared) {
                            logViewModel.startPolling()
                        }
                    }
                }
                launch {
                    startupCoordinator.serverStarted.collect { started ->
                        btStopServer.isEnabled = started
                    }
                }
                launch {
                    startupCoordinator.permissionDeniedToastPending.collect { pending ->
                        if (pending) {
                            startupCoordinator.consumePermissionDeniedToast()
                            Toast.makeText(this@MainActivity, "Notification permission denied", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        val appContext = applicationContext
        val targetNodeDir = nodeDir
        val initiatedNow = startupCoordinator.ensureStartup(
            clearOldLog = {
                // Clear old log file to prevent showing stale logs on startup
                try {
                    val logFile = File("$targetNodeDir/nms.log")
                    if (logFile.exists()) logFile.delete()
                } catch (_: Exception) { /* ignore */ }
            },
            prepareAssets = {
                if (wasAPKUpdated(appContext)) {
                    Log.d(TAG, "APK updated, copying assets...")
                    val nodeDirReference = File(targetNodeDir)
                    if (nodeDirReference.exists()) deleteFolderRecursively(File(targetNodeDir))
                    copyAssetFolder(appContext.assets, "nodejs-project", targetNodeDir)
                    saveLastUpdateTime(appContext)
                    Log.d(TAG, "Assets copied")
                }
                Log.d(TAG, "Assets ready")
            },
            startService = { startForegroundServiceCompat(appContext) },
            startNode = { startNode(targetNodeDir) }
        )

        if (initiatedNow) {
            Log.d(TAG, "First run: starting parallel asset-copy + permission-request")
            requestPermissionIfNeeded()
        } else {
            // Activity recreated (config change, permission dialog, etc.)
            Log.d(TAG, "Activity recreated: permissionRequest=${startupCoordinator.permissionRequestState}")
            if (startupCoordinator.permissionRequestState == ServerStartupCoordinator.PermissionRequestState.AWAITING_RESUME) {
                requestPermissionIfNeeded()
            }
        }

        // Initialize URL RecyclerView and retain URLs in ViewModel across configuration changes
        val rvUrls = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvUrls)
        val urlLayoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        rvUrls.layoutManager = urlLayoutManager
        urlAdapter = UrlAdapter { url ->
            // Copy URL to clipboard when tapped
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("RTMP URL", url)
            clipboard.setPrimaryClip(clip)
        }
        rvUrls.adapter = urlAdapter

        urlViewModel = androidx.lifecycle.ViewModelProvider(this).get(UrlViewModel::class.java)
        val cachedUrls = urlViewModel.urls.value
        if (cachedUrls.isNotEmpty()) {
            urlAdapter.submitList(cachedUrls) {
                initialUrlsCommitted = true
                tryRestoreScrollPosition()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                urlViewModel.urls.collect { urls ->
                    urlAdapter.submitList(urls) {
                        if (urls.isNotEmpty()) {
                            initialUrlsCommitted = true
                            tryRestoreScrollPosition()
                        }
                    }
                }
            }
        }
        urlViewModel.refreshUrls()
    }

    /**
     * Restores the saved ScrollView position once both rvUrls and rvLogs have committed
     * their initial items after a configuration change, ensuring child.height reflects both lists.
     */
    private fun tryRestoreScrollPosition() {
        if (!ScrollStateHelper.canRestoreScroll(
                pendingScrollRestore = pendingScrollRestore,
                initialUrlsCommitted = initialUrlsCommitted,
                initialLogsCommitted = initialLogsCommitted
            )
        ) {
            return
        }
        pendingScrollRestore = false
        scrollView.post {
            if (scrollView.isNotEmpty()) {
                val child = scrollView.getChildAt(0)
                val targetY = ScrollStateHelper.computeRestoredScrollY(
                    savedScrollY = savedScrollY,
                    savedFollowingBottom = savedFollowingBottom,
                    viewportHeight = scrollView.height,
                    contentHeight = child.height
                )
                if (targetY == null) {
                    scrollView.fullScroll(android.view.View.FOCUS_DOWN)
                } else {
                    scrollView.scrollTo(0, targetY)
                }
            }
        }
    }

    /**
     * Resolve notification permission (Track 2).
     * Reports result to [startupCoordinator] when resolved immediately,
     * or defers to [onResume] / [onRequestPermissionsResult].
     */
    private fun requestPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                Log.d(TAG, "Notification permission already granted")
                startupCoordinator.onPermissionResolved(true)
            // Guard: requestPermissions() can recreate the Activity; without this check
            // the new Activity would re-call requestPermissions() in an infinite loop.
            } else if (startupCoordinator.permissionRequestState != ServerStartupCoordinator.PermissionRequestState.IN_FLIGHT) {
                Log.d(TAG, "Requesting notification permission")
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    if (startupCoordinator.beginPermissionRequest()) {
                        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
                    }
                } else {
                    startupCoordinator.markPermissionAwaitingResume()
                }
            }
        } else {
            // Pre-Tiramisu: no runtime permission needed
            startupCoordinator.onPermissionResolved(true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            startupCoordinator.consumeAwaitingResume()
        ) {
            // We're guaranteed to be RESUMED here, so request directly
            // (don't go through requestPermissionIfNeeded which re-checks lifecycle state)
            Log.d(TAG, "Requesting notification permission (from onResume)")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (this::scrollView.isInitialized && scrollView.isNotEmpty()) {
            val child = scrollView.getChildAt(0)
            outState.putInt(STATE_SCROLL_Y, scrollView.scrollY)
            outState.putBoolean(
                STATE_FOLLOWING_BOTTOM,
                ScrollStateHelper.isFollowingOverflowBottom(
                    scrollY = scrollView.scrollY,
                    viewportHeight = scrollView.height,
                    contentHeight = child.height
                )
            )
        }
    }

    override fun onStart() {
        super.onStart()
        // Register network callback to auto-refresh IPs on changes
        try {
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refreshIps()
                }

                override fun onLost(network: Network) {
                    refreshIps()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    refreshIps()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: android.net.NetworkCapabilities) {
                    // IP addressing or capability changes
                    refreshIps()
                }
            }

            // Prefer registerDefaultNetworkCallback when available to get broad updates
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivityManager?.registerDefaultNetworkCallback(networkCallback!!)
            } else {
                val req = NetworkRequest.Builder().build()
                connectivityManager?.registerNetworkCallback(req, networkCallback!!)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Register hotspot/tethering broadcasts for broad device support
        try {
            hotspotReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: android.content.Intent?) {
                    // Any hotspot/tethering related intent -> refresh IPs
                    refreshIps()
                }
            }
            val filter = android.content.IntentFilter()
            // Android Wi-Fi AP state change (may be vendor specific)
            filter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            // Tethering state change (vendor specific action exists on some devices)
            filter.addAction("android.net.conn.TETHER_STATE_CHANGED")
            registerReceiver(hotspotReceiver, filter)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onStop() {
        // Unregister network callback to avoid leaks
        try {
            if (connectivityManager != null && networkCallback != null) {
                connectivityManager?.unregisterNetworkCallback(networkCallback!!)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Unregister hotspot receiver
        try {
            if (hotspotReceiver != null) {
                unregisterReceiver(hotspotReceiver)
                hotspotReceiver = null
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        super.onStop()
        logViewModel.stopPolling()
    }

    private fun refreshIps() {
        urlViewModel.refreshUrls()
    }

    // removed unused native declaration; keep main external API above

    @Throws(IOException::class)
    private fun copyFile(`in`: InputStream, out: OutputStream) {
        `in`.use { input ->
            out.use { output ->
                input.copyTo(output)
            }
        }
    }

    // Returns list of device IP addresses (IPv4 only, excluding loopback and mobile data)
    private fun getDeviceIpList(): List<String> {
        val ipList = mutableListOf<String>()
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            val mobileIfRegex = Regex("(?i).*(rmnet|ccmni|pdp|wwan|rmnet_data|rmnet_qti).*")
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val ifName = nif.name ?: nif.displayName ?: ""
                if (mobileIfRegex.matches(ifName)) continue
                
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        ipList.add(host)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return ipList
    }

    // Returns a formatted string containing device IPs on available network interfaces
    private fun getDeviceIps(): String {
        val sb = StringBuilder()
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            // common mobile interface name patterns to exclude (rmnet, ccmni, pdp, wwan, etc.)
            val mobileIfRegex = Regex("(?i).*(rmnet|ccmni|pdp|wwan|rmnet_data|rmnet_qti).*")
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val ifName = nif.name ?: nif.displayName ?: ""
                if (mobileIfRegex.matches(ifName)) {
                    // skip mobile data interfaces
                    continue
                }
                val addrs = nif.inetAddresses
                val linePrefix = "${nif.displayName}: "
                val entries = mutableListOf<String>()
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    // Only include IPv4 addresses (filter out IPv6)
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        entries.add(host)
                    }
                }
                if (entries.isNotEmpty()) {
                    sb.append(linePrefix)
                    sb.append(entries.joinToString(", "))
                    sb.append("\n")
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return "Error enumerating IPs\n"
        }
        val result = sb.toString().ifEmpty { "No network interfaces found\n" }
        return result
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            Log.d(TAG, "Permission result: granted=$granted")
            startupCoordinator.onPermissionResolved(granted)
        }
    }

}


