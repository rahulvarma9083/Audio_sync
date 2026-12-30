package com.audiosync.dual

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.audiosync.dual.databinding.ActivityMainBinding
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

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val ip = binding.etPeerIp.text?.toString()?.trim().orEmpty()
            if (ip.isEmpty()) {
                binding.tvStatus.text = "Enter Phone 2 IP or tap Find first."
                return@registerForActivityResult
            }
            getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                .putString(Protocol.PREF_LAST_PEER_IP, ip).apply()
            val intent = Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_START
                putExtra(SenderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SenderService.EXTRA_RESULT_DATA, result.data)
                putExtra(SenderService.EXTRA_PEER_IP, ip)
            }
            ContextCompat.startForegroundService(this, intent)
            binding.btnStartSender.text = "Stop Streaming"
        } else {
            binding.tvStatus.text = "Screen/audio capture permission cancelled."
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Proceed when user taps action buttons again or directly after grant
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SenderService.BROADCAST_STATUS) return
            val text = intent.getStringExtra(SenderService.EXTRA_STATUS_TEXT) ?: return
            val delayMs = intent.getIntExtra(
                SenderService.EXTRA_TARGET_DELAY_MS,
                Protocol.DEFAULT_DELAY_MS
            )
            val running = intent.getBooleanExtra(SenderService.EXTRA_RUNNING, false)
            binding.tvStatus.text = text
            updateDelayUi(delayMs)
            if (senderMode) {
                binding.btnStartSender.text = if (running) "Stop Streaming" else "Start Streaming"
            } else {
                binding.btnStartReceiver.text = if (running) "Stop Receiving" else "Start Receiving"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE)
        val savedIp = prefs.getString(Protocol.PREF_LAST_PEER_IP, "") ?: ""
        val savedDelay = prefs.getInt(Protocol.PREF_SAVED_DELAY_MS, Protocol.DEFAULT_DELAY_MS)
        binding.etPeerIp.setText(savedIp)
        updateDelayUi(savedDelay)
        refreshLocalIp()
        requestNeededPermissions()

        binding.modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            senderMode = checkedId == R.id.btnModeSender
            binding.cardSender.visibility = if (senderMode) View.VISIBLE else View.GONE
            binding.cardReceiver.visibility = if (senderMode) View.GONE else View.VISIBLE
            if (!senderMode) refreshLocalIp()
        }

        binding.btnDiscover.setOnClickListener {
            binding.tvStatus.text = "Searching for Phone 2 on Wi-Fi / hotspot..."
            val lock = DiscoveryHelper.acquireMulticastLock(this)
            uiScope.launch {
                val foundIp = withContext(Dispatchers.IO) {
                    DiscoveryHelper.discoverReceiver(2500)
                }
                lock?.let { if (it.isHeld) it.release() }
                if (foundIp != null) {
                    binding.etPeerIp.setText(foundIp)
                    getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(Protocol.PREF_LAST_PEER_IP, foundIp).apply()
                    binding.tvStatus.text = "Found Phone 2 at $foundIp!"
                } else {
                    binding.tvStatus.text =
                        "No receiver found. Make sure Phone 2 is in Receiver mode on the same Wi-Fi/hotspot, or type its IP."
                }
            }
        }

        binding.btnStartSender.setOnClickListener {
            if (SenderService.isRunning) {
                startService(Intent(this, SenderService::class.java).apply {
                    action = SenderService.ACTION_STOP
                })
                binding.btnStartSender.text = "Start Streaming"
            } else {
                if (!hasRecordPermission()) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    binding.tvStatus.text = "Grant Microphone permission (required for internal audio capture) and tap Start Streaming again."
                    return@setOnClickListener
                }
                val ip = binding.etPeerIp.text?.toString()?.trim().orEmpty()
                if (ip.isEmpty()) {
                    binding.tvStatus.text = "Enter Phone 2 IP or tap Find first."
                    return@setOnClickListener
                }
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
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
            } else {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, ReceiverService::class.java).apply {
                        action = ReceiverService.ACTION_START
                    }
                )
                binding.btnStartReceiver.text = "Stop Receiving"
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
                getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(Protocol.PREF_SAVED_DELAY_MS, delayMs).apply()
                if (senderMode && SenderService.isRunning) {
                    startService(Intent(this@MainActivity, SenderService::class.java).apply {
                        action = SenderService.ACTION_SET_DELAY
                        putExtra(SenderService.EXTRA_DELAY_MS, delayMs)
                    })
                } else if (!senderMode && ReceiverService.isRunning) {
                    startService(Intent(this@MainActivity, ReceiverService::class.java).apply {
                        action = ReceiverService.ACTION_SET_DELAY
                        putExtra(ReceiverService.EXTRA_DELAY_MS, delayMs)
                    })
                }
            }
        })
    }

    private fun updateDelayUi(delayMs: Int) {
        val clamped = delayMs.coerceIn(Protocol.MIN_DELAY_MS, Protocol.MAX_DELAY_MS)
        binding.tvDelayValue.text = "$clamped ms"
        binding.seekDelay.progress = clamped - Protocol.MIN_DELAY_MS
    }

    private fun refreshLocalIp() {
        val ip = DiscoveryHelper.getLocalIpv4Address() ?: "Unavailable (connect Wi-Fi/hotspot)"
        binding.tvLocalIp.text = "This phone's IP: $ip"
    }

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNeededPermissions() {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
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

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
