package com.audiosync.dual

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.audiosync.dual.databinding.ActivityMainBinding
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var senderMode = true
    private var iphoneMode = false
    private var pendingWebMode = false
    private var pairedSessionKey: String? = null
    private var currentDelayMs: Int = Protocol.DEFAULT_DELAY_MS

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (raw == null) {
            binding.tvStatus.text = "QR scan cancelled."
            return@registerForActivityResult
        }
        val payload = PairingPayload.parse(raw)
        if (payload == null) {
            binding.tvStatus.text = "Invalid AudioSync QR code. Scan the QR shown on Phone 2."
            return@registerForActivityResult
        }
        pairedSessionKey = payload.keyBase64
        binding.etPeerIp.setText(payload.ip)
        getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
            .putString(Protocol.PREF_LAST_PEER_IP, payload.ip)
            .putString(Protocol.PREF_SESSION_KEY, payload.keyBase64)
            .apply()
        updateSecurityBadge(encrypted = true)

        // Multi-Phone Party Mode: if already streaming to Android peers, add this phone live!
        if (SenderService.isRunning && SenderService.currentWebUrl.isNullOrBlank()) {
            startService(Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_ADD_PEER
                putExtra(SenderService.EXTRA_PEER_IP, payload.ip)
                putExtra(SenderService.EXTRA_SESSION_KEY, payload.keyBase64)
            })
            binding.tvStatus.text = "Adding ${payload.ip} to party..."
            return@registerForActivityResult
        }

        binding.tvStatus.text = "Paired with ${payload.ip} · Starting..."
        // Auto-trigger MediaProjection so user connects in one flow!
        launchSenderCapture()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            if (pendingWebMode) {
                pendingWebMode = false
                val intent = Intent(this, SenderService::class.java).apply {
                    action = SenderService.ACTION_START
                    putExtra(SenderService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(SenderService.EXTRA_RESULT_DATA, result.data)
                    putExtra(SenderService.EXTRA_WEB_MODE, true)
                }
                ContextCompat.startForegroundService(this, intent)
                binding.btnStartIphone.text = "Stop iPhone Share"
                binding.tvIphoneStatus.text = "Starting local server..."
                updateStateBadge(running = true)
                return@registerForActivityResult
            }
            val ip = binding.etPeerIp.text?.toString()?.trim().orEmpty()
            if (ip.isEmpty() || !PairingPayload.isValidIpv4(ip)) {
                binding.tvStatus.text = "Scan QR or enter valid IP"
                return@registerForActivityResult
            }
            getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                .putString(Protocol.PREF_LAST_PEER_IP, ip).apply()
            val intent = Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_START
                putExtra(SenderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SenderService.EXTRA_RESULT_DATA, result.data)
                putExtra(SenderService.EXTRA_PEER_IP, ip)
                putExtra(SenderService.EXTRA_WEB_MODE, false)
                pairedSessionKey?.let { putExtra(SenderService.EXTRA_SESSION_KEY, it) }
            }
            ContextCompat.startForegroundService(this, intent)
            binding.btnStartSender.text = "Stop"
            updateStateBadge(running = true)
            updateSecurityBadge(encrypted = pairedSessionKey != null)
        } else {
            pendingWebMode = false
            binding.tvStatus.text = "Permission cancelled"
            binding.tvIphoneStatus.text = "Permission cancelled"
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // User can tap action button again once granted
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SenderService.BROADCAST_STATUS) return
            val text = intent.getStringExtra(SenderService.EXTRA_STATUS_TEXT) ?: return
            val delayMs = intent.getIntExtra(
                SenderService.EXTRA_TARGET_DELAY_MS,
                currentDelayMs
            )
            val running = intent.getBooleanExtra(SenderService.EXTRA_RUNNING, false)
            val encrypted = intent.getBooleanExtra(SenderService.EXTRA_ENCRYPTED, false)
            val qrUri = intent.getStringExtra(SenderService.EXTRA_QR_URI)
            val localIp = intent.getStringExtra(SenderService.EXTRA_LOCAL_IP)
            val webUrl = intent.getStringExtra(SenderService.EXTRA_WEB_URL)

            binding.tvStatus.text = text
            updateDelayUi(delayMs)
            updateStateBadge(running)
            if (running) {
                updateSecurityBadge(encrypted)
            }

            if (iphoneMode) {
                binding.btnStartIphone.text = if (running) "Stop iPhone Share" else "Start iPhone Share"
                binding.tvIphoneStatus.text = text
                if (running && !webUrl.isNullOrBlank()) {
                    renderIphoneQr(webUrl)
                } else if (!running) {
                    binding.iphoneQrContainer.visibility = View.GONE
                    binding.tvIphoneUrl.visibility = View.GONE
                    binding.tvIphoneStatus.text = "No app needed · Open in Safari"
                }
            } else if (senderMode) {
                binding.btnStartSender.text = if (running) "Stop" else "Stream"
                binding.btnScanQr.text = if (running && SenderService.currentWebUrl.isNullOrBlank()) {
                    "Add Another Phone"
                } else {
                    "Scan QR to Connect"
                }
            } else {
                binding.btnStartReceiver.text = if (running) "Stop Receiving" else "Start Receiving"
                if (!localIp.isNullOrBlank()) {
                    binding.tvLocalIp.text = "IP: $localIp"
                }
                if (running && !qrUri.isNullOrBlank()) {
                    renderQrCode(qrUri)
                } else if (!running) {
                    binding.qrContainer.visibility = View.GONE
                    binding.tvQrHint.text = "Tap Start to show QR code"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Proper edge-to-edge top/bottom safe insets so header never overlaps status bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val side = (22 * resources.displayMetrics.density).toInt()
            v.setPadding(
                side,
                bars.top + (12 * resources.displayMetrics.density).toInt(),
                side,
                bars.bottom + (16 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        // Hardware-accelerated GPU blur on ambient backdrop layer (same technique as LastWave on Android 12+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            binding.ambientBackdrop.setRenderEffect(
                RenderEffect.createBlurEffect(110f, 110f, Shader.TileMode.CLAMP)
            )
        }

        val prefs = getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE)
        val savedIp = prefs.getString(Protocol.PREF_LAST_PEER_IP, "") ?: ""
        currentDelayMs = prefs.getInt(Protocol.PREF_SAVED_DELAY_MS, Protocol.DEFAULT_DELAY_MS)
        pairedSessionKey = prefs.getString(Protocol.PREF_SESSION_KEY, null)

        binding.etPeerIp.setText(savedIp)
        updateDelayUi(currentDelayMs)
        updateSecurityBadge(encrypted = pairedSessionKey != null)
        refreshLocalIp()
        requestNeededPermissions()
        attachPressAnimations()
        playSplashAnimation()
        checkForAppUpdate()

        val selectTab: (Int) -> Unit = { selected ->
            senderMode = selected == 0
            iphoneMode = selected == 2
            binding.cardSender.visibility = if (senderMode) View.VISIBLE else View.GONE
            binding.cardReceiver.visibility = if (selected == 1) View.VISIBLE else View.GONE
            binding.cardIphone.visibility = if (iphoneMode) View.VISIBLE else View.GONE
            binding.layoutSyncBar.visibility = if (iphoneMode) View.GONE else View.VISIBLE

            val tabs = listOf(binding.btnModeSender, binding.btnModeReceiver, binding.btnModeIphone)
            tabs.forEachIndexed { idx, tv ->
                if (idx == selected) {
                    tv.setBackgroundResource(R.drawable.bg_pill_active)
                    tv.setTextColor(Color.BLACK)
                } else {
                    tv.background = null
                    tv.setTextColor(Color.argb(180, 255, 255, 255))
                }
            }

            if (iphoneMode) {
                val activeWeb = SenderService.currentWebUrl
                if (SenderService.isRunning && !activeWeb.isNullOrBlank()) {
                    renderIphoneQr(activeWeb)
                    binding.btnStartIphone.text = "Stop iPhone Share"
                } else {
                    binding.iphoneQrContainer.visibility = View.GONE
                    binding.tvIphoneUrl.visibility = View.GONE
                    binding.btnStartIphone.text = "Start iPhone Share"
                }
                updateStateBadge(SenderService.isRunning && !activeWeb.isNullOrBlank())
            } else if (!senderMode) {
                refreshLocalIp()
                val activeQr = ReceiverService.currentQrUri
                if (ReceiverService.isRunning && !activeQr.isNullOrBlank()) {
                    renderQrCode(activeQr)
                }
                binding.btnStartReceiver.text =
                    if (ReceiverService.isRunning) "Stop Receiving" else "Start Receiving"
                updateStateBadge(ReceiverService.isRunning)
            } else {
                binding.btnStartSender.text =
                    if (SenderService.isRunning) "Stop" else "Stream"
                updateStateBadge(SenderService.isRunning)
            }
        }
        binding.btnModeSender.setOnClickListener { selectTab(0) }
        binding.btnModeReceiver.setOnClickListener { selectTab(1) }
        binding.btnModeIphone.setOnClickListener { selectTab(2) }

        binding.btnStartIphone.setOnClickListener {
            if (SenderService.isRunning && !SenderService.currentWebUrl.isNullOrBlank()) {
                startService(Intent(this, SenderService::class.java).apply {
                    action = SenderService.ACTION_STOP
                })
                binding.btnStartIphone.text = "Start iPhone Share"
                binding.iphoneQrContainer.visibility = View.GONE
                binding.tvIphoneUrl.visibility = View.GONE
                binding.tvIphoneStatus.text = "No app needed · Open in Safari"
                updateStateBadge(false)
            } else {
                if (!hasLocalNetworkPermission()) {
                    requestLocalNetworkPermission()
                    binding.tvIphoneStatus.text = "Grant Local Network permission first"
                    return@setOnClickListener
                }
                if (!hasRecordPermission()) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    binding.tvIphoneStatus.text = "Grant Microphone permission first"
                    return@setOnClickListener
                }
                pendingWebMode = true
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        binding.tvManualToggle.setOnClickListener {
            val showing = binding.rowManualIp.visibility == View.VISIBLE
            binding.rowManualIp.visibility = if (showing) View.GONE else View.VISIBLE
            binding.tvManualToggle.text = if (showing) "Use IP instead" else "Hide IP"
        }

        binding.btnScanQr.setOnClickListener {
            if (!hasCameraPermission()) {
                permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                binding.tvStatus.text = "Grant Camera permission and tap Scan QR again."
                return@setOnClickListener
            }
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Point at Phone 2's AudioSync QR code")
                setBeepEnabled(true)
                setOrientationLocked(true)
            }
            qrScanLauncher.launch(options)
        }

        binding.btnDiscover.setOnClickListener {
            if (!hasLocalNetworkPermission()) {
                requestLocalNetworkPermission()
                binding.tvStatus.text = "Grant Local Network permission and tap Find again."
                return@setOnClickListener
            }
            binding.tvStatus.text = "Scanning Wi-Fi / hotspot subnet for Phone 2..."
            val lock = DiscoveryHelper.acquireMulticastLock(this)
            uiScope.launch {
                val foundIp = withContext(Dispatchers.IO) {
                    DiscoveryHelper.discoverReceiver(2500)
                }
                lock?.let { if (it.isHeld) it.release() }
                if (foundIp != null) {
                    binding.etPeerIp.setText(foundIp)
                    // Clear old QR key if user switched to manual discovery
                    pairedSessionKey = null
                    getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(Protocol.PREF_LAST_PEER_IP, foundIp)
                        .remove(Protocol.PREF_SESSION_KEY)
                        .apply()
                    updateSecurityBadge(encrypted = false)
                    binding.tvStatus.text = "Found Phone 2 at $foundIp! (Tip: scan QR for encryption)"
                } else {
                    binding.tvStatus.text =
                        "No receiver found. Tip: tap Start Receiving on Phone 2 and use Scan Receiver QR Code."
                }
            }
        }

        binding.btnStartSender.setOnClickListener {
            if (SenderService.isRunning) {
                startService(Intent(this, SenderService::class.java).apply {
                    action = SenderService.ACTION_STOP
                })
                binding.btnStartSender.text = "Start Streaming"
                updateStateBadge(false)
            } else {
                launchSenderCapture()
            }
        }

        binding.btnAutoCalibrate.setOnClickListener {
            if (!hasRecordPermission()) {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                binding.tvStatus.text = "Please grant Microphone permission and tap Auto-Sync again."
                return@setOnClickListener
            }
            if (!SenderService.isRunning) {
                binding.tvStatus.text = "Start Streaming first so Phone 1 & Phone 2 clocks are synced."
                return@setOnClickListener
            }
            startService(Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_CALIBRATE
            })
        }

        binding.btnStartReceiver.setOnClickListener {
            if (ReceiverService.isRunning) {
                startService(Intent(this, ReceiverService::class.java).apply {
                    action = ReceiverService.ACTION_STOP
                })
                binding.btnStartReceiver.text = "Start Receiving"
                binding.qrContainer.visibility = View.GONE
                binding.tvQrHint.text = "Tap Start Receiving to generate a fresh encrypted QR code"
                updateStateBadge(false)
            } else {
                if (!hasLocalNetworkPermission()) {
                    requestLocalNetworkPermission()
                    binding.tvStatus.text = "Grant Local Network permission and tap Start Receiving again."
                    return@setOnClickListener
                }
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, ReceiverService::class.java).apply {
                        action = ReceiverService.ACTION_START
                    }
                )
                binding.btnStartReceiver.text = "Stop Receiving"
                updateStateBadge(true)
            }
        }

        binding.seekDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val delayMs = progress + Protocol.MIN_DELAY_MS
                binding.tvDelayValue.text = "$delayMs ms"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val delayMs = (seekBar?.progress ?: 0) + Protocol.MIN_DELAY_MS
                applyDelay(delayMs)
            }
        })

        binding.btnDelayMinus.setOnClickListener {
            applyDelay(currentDelayMs - 5)
        }
        binding.btnDelayPlus.setOnClickListener {
            applyDelay(currentDelayMs + 5)
        }
    }

    private fun launchSenderCapture() {
        if (!hasLocalNetworkPermission()) {
            requestLocalNetworkPermission()
            binding.tvStatus.text = "Grant Local Network permission and tap Start Streaming again."
            return
        }
        if (!hasRecordPermission()) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            binding.tvStatus.text =
                "Grant Microphone permission (required for internal audio capture) and tap Start Streaming again."
            return
        }
        val ip = binding.etPeerIp.text?.toString()?.trim().orEmpty()
        if (ip.isEmpty() || !PairingPayload.isValidIpv4(ip)) {
            binding.tvStatus.text = "Scan Phone 2's QR code or enter a valid IPv4 address first."
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        pendingWebMode = false
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun renderIphoneQr(url: String) {
        uiScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                PairingPayload.generateQrBitmap(url, 560)
            }
            binding.ivIphoneQr.setImageBitmap(bmp)
            binding.iphoneQrContainer.visibility = View.VISIBLE
            binding.tvIphoneUrl.text = url
            binding.tvIphoneUrl.visibility = View.VISIBLE
        }
    }

    private fun renderQrCode(uri: String) {
        uiScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                PairingPayload.generateQrBitmap(uri, 560)
            }
            binding.ivQrCode.setImageBitmap(bmp)
            binding.qrContainer.visibility = View.VISIBLE
            binding.tvQrHint.text = "Scan from Phone 1"
        }
    }

    private fun applyDelay(rawDelayMs: Int) {
        val delayMs = rawDelayMs.coerceIn(Protocol.MIN_DELAY_MS, Protocol.MAX_DELAY_MS)
        currentDelayMs = delayMs
        updateDelayUi(delayMs)
        getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(Protocol.PREF_SAVED_DELAY_MS, delayMs).apply()
        if (senderMode && SenderService.isRunning) {
            startService(Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_SET_DELAY
                putExtra(SenderService.EXTRA_DELAY_MS, delayMs)
            })
        } else if (!senderMode && ReceiverService.isRunning) {
            startService(Intent(this, ReceiverService::class.java).apply {
                action = ReceiverService.ACTION_SET_DELAY
                putExtra(ReceiverService.EXTRA_DELAY_MS, delayMs)
            })
        }
    }

    private fun updateDelayUi(delayMs: Int) {
        val clamped = delayMs.coerceIn(Protocol.MIN_DELAY_MS, Protocol.MAX_DELAY_MS)
        currentDelayMs = clamped
        binding.tvDelayValue.text = "$clamped ms"
        binding.seekDelay.progress = clamped - Protocol.MIN_DELAY_MS
    }

    private fun updateStateBadge(running: Boolean) {
        binding.tvStateBadge.text = if (running) "LIVE" else "IDLE"
        binding.tvStateBadge.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.accent_teal else R.color.text_secondary)
        )
        binding.dotState.alpha = if (running) 1.0f else 0.35f
        binding.pulseVisualizer.isLive = running
    }

    private fun updateSecurityBadge(encrypted: Boolean) {
        if (encrypted) {
            binding.tvSecurityBadge.setBackgroundResource(R.drawable.bg_badge_secure)
            binding.tvSecurityBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.tvSecurityBadge.text = "Encrypted"
        } else {
            binding.tvSecurityBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
            binding.tvSecurityBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            binding.tvSecurityBadge.text = "Not paired"
        }
    }

    private fun refreshLocalIp() {
        val ip = DiscoveryHelper.getLocalIpv4Address() ?: "Unavailable (connect Wi-Fi/hotspot)"
        binding.tvLocalIp.text = "IP: $ip"
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(
                this,
                "android.permission.ACCESS_LOCAL_NETWORK"
            ) == PackageManager.PERMISSION_GRANTED

    private fun requestLocalNetworkPermission() {
        if (Build.VERSION.SDK_INT >= 37) {
            permissionLauncher.launch(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"))
        }
    }

    private fun requestNeededPermissions() {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 37) {
            list.add("android.permission.ACCESS_LOCAL_NETWORK")
        }
        val missing = list.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(SenderService.BROADCAST_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
        super.onStop()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressAnimations() {
        val springViews = listOf(
            binding.btnScanQr,
            binding.btnStartSender,
            binding.btnAutoCalibrate,
            binding.btnStartReceiver,
            binding.btnStartIphone,
            binding.btnDelayMinus,
            binding.btnDelayPlus,
            binding.btnDiscover,
            binding.btnModeSender,
            binding.btnModeReceiver,
            binding.btnModeIphone,
            binding.tvManualToggle
        )
        for (v in springViews) {
            v.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().cancel()
                        view.animate()
                            .scaleX(0.94f)
                            .scaleY(0.94f)
                            .alpha(0.86f)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().cancel()
                        view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .alpha(1f)
                            .setDuration(220L)
                            .setInterpolator(OvershootInterpolator(2.2f))
                            .start()
                    }
                }
                false // Allow normal click handling
            }
        }
    }

    private fun playSplashAnimation() {
        binding.rootContent.alpha = 0f
        binding.rootContent.scaleX = 0.96f
        binding.rootContent.scaleY = 0.96f

        binding.splashLogoView.start(
            onReadyToReveal = {
                if (isFinishing || isDestroyed) return@start
                binding.splashOverlay.animate()
                    .alpha(0f)
                    .setDuration(320L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        binding.splashOverlay.visibility = View.GONE
                    }
                    .start()

                binding.rootContent.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(420L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            },
            onFinished = {
                binding.splashOverlay.visibility = View.GONE
            }
        )
    }

    private fun checkForAppUpdate() {
        val currentVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
        uiScope.launch {
            val info = withContext(Dispatchers.IO) {
                AppUpdater.checkForUpdate(currentVersion)
            } ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            showLiquidGlassUpdateDialog(info)
        }
    }

    private fun showLiquidGlassUpdateDialog(info: AppUpdater.UpdateInfo) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_update, null)
        dialog.setContentView(view)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setDimAmount(0.62f)
        }

        val tvVersion = view.findViewById<TextView>(R.id.tvUpdateVersion)
        val tvNotes = view.findViewById<TextView>(R.id.tvUpdateNotes)
        val pbUpdate = view.findViewById<ProgressBar>(R.id.pbUpdate)
        val btnLater = view.findViewById<View>(R.id.btnUpdateLater)
        val btnNow = view.findViewById<TextView>(R.id.btnUpdateNow)

        tvVersion.text = "v${info.version}"
        tvNotes.text = if (info.notes.isNotBlank()) info.notes else "Improvements and fixes."

        btnLater.setOnClickListener { dialog.dismiss() }
        btnNow.setOnClickListener {
            btnNow.isEnabled = false
            btnLater.isEnabled = false
            btnNow.text = "Downloading..."
            pbUpdate.visibility = View.VISIBLE
            uiScope.launch {
                val apk = withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(this@MainActivity, info.apkUrl)
                }
                if (apk != null) {
                    val started = AppUpdater.promptInstall(this@MainActivity, apk)
                    if (!started) {
                        btnNow.isEnabled = true
                        btnLater.isEnabled = true
                        btnNow.text = "Install"
                        pbUpdate.visibility = View.GONE
                        tvNotes.text = "Allow installs from AudioSync, then tap Install."
                    } else {
                        dialog.dismiss()
                    }
                } else {
                    btnNow.isEnabled = true
                    btnLater.isEnabled = true
                    btnNow.text = "Retry"
                    pbUpdate.visibility = View.GONE
                    tvNotes.text = "Download failed. Check internet and retry."
                }
            }
        }
        dialog.show()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
