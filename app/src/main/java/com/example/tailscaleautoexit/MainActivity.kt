package com.example.tailscaleautoexit

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.example.tailscaleautoexit.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private var isSyncingUi = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Notification permission is recommended for background alerts and monitor status",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        syncUiFromPrefs()
        bindListeners()

        if (prefs.shouldRunService) {
            requestNotificationPermissionIfNeeded()
            MonitorService.start(this)
        }
    }

    override fun onResume() {
        super.onResume()
        syncUiFromPrefs()
        refreshStatusTexts()
    }

    private fun syncUiFromPrefs() {
        isSyncingUi = true
        try {
            if (!binding.exitNodeInput.hasFocus()) {
                binding.exitNodeInput.setText(prefs.exitNodeName)
            }
            if (!binding.cellularExitNodeInput.hasFocus()) {
                binding.cellularExitNodeInput.setText(prefs.cellularExitNodeName)
            }
            if (!binding.graceMinutesInput.hasFocus()) {
                binding.graceMinutesInput.setText(prefs.exitNodeGraceMinutes.toString())
            }
            binding.enableSwitch.isChecked = prefs.isEnabled
            binding.runAsExitNodeSwitch.isChecked = prefs.runAsExitNodeMode
            binding.requireChargingSwitch.isChecked = prefs.requireCharging
            binding.triggerWifiSwitch.isChecked = prefs.triggerOnWifi
            binding.triggerCellularSwitch.isChecked = prefs.triggerOnCellular
            if (!binding.minBatteryPercentInput.hasFocus()) {
                binding.minBatteryPercentInput.setText(prefs.minBatteryPercent.toString())
            }
            binding.connectVpnSwitch.isChecked = prefs.connectVpnOnTrigger
            binding.disconnectVpnSwitch.isChecked = prefs.disconnectVpnOnExit

            binding.webPanelSwitch.isChecked = prefs.webPanelEnabled
            if (!binding.webPanelPortInput.hasFocus()) {
                binding.webPanelPortInput.setText(prefs.webPanelPort.toString())
            }
            if (!binding.webPanelPinInput.hasFocus()) {
                binding.webPanelPinInput.setText(prefs.webPanelPin)
            }

            binding.chargeAlertSwitch.isChecked = prefs.chargeAlertEnabled
            if (!binding.chargeAlertPercentInput.hasFocus()) {
                binding.chargeAlertPercentInput.setText(prefs.chargeAlertPercent.toString())
            }
        } finally {
            isSyncingUi = false
        }
        refreshStatusTexts()
    }

    private fun bindListeners() {
        binding.exitNodeInput.doAfterTextChanged { text ->
            if (isSyncingUi) return@doAfterTextChanged
            prefs.exitNodeName = text?.toString()?.trim() ?: ""
        }

        binding.cellularExitNodeInput.doAfterTextChanged { text ->
            if (isSyncingUi) return@doAfterTextChanged
            prefs.cellularExitNodeName = text?.toString()?.trim() ?: ""
        }

        binding.runAsExitNodeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.runAsExitNodeMode = isChecked
            MonitorService.refresh(this)
        }

        binding.requireChargingSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.requireCharging = isChecked
            MonitorService.refresh(this)
        }

        binding.triggerWifiSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.triggerOnWifi = isChecked
            MonitorService.refresh(this)
        }

        binding.triggerCellularSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.triggerOnCellular = isChecked
            MonitorService.refresh(this)
        }

        binding.connectVpnSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.connectVpnOnTrigger = isChecked
            MonitorService.refresh(this)
        }

        binding.disconnectVpnSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.disconnectVpnOnExit = isChecked
            MonitorService.refresh(this)
        }

        binding.enableSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            if (isChecked && !prefs.runAsExitNodeMode && prefs.exitNodeName.isBlank()) {
                isSyncingUi = true
                binding.enableSwitch.isChecked = false
                isSyncingUi = false
                Toast.makeText(this, "Enter a remote exit node name first", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }

            prefs.isEnabled = isChecked
            reconcileServiceState()
        }

        binding.webPanelSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.webPanelEnabled = isChecked
            reconcileServiceState()
        }

        binding.chargeAlertSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            saveNumericInputs(showValidationToast = true)
            prefs.chargeAlertEnabled = isChecked
            reconcileServiceState()
        }

        binding.applyPanelConfigButton.setOnClickListener {
            if (!saveNumericInputs(showValidationToast = true)) return@setOnClickListener
            prefs.webPanelPin = binding.webPanelPinInput.text?.toString()?.trim() ?: ""
            reconcileServiceState()
            Toast.makeText(this, "Applied panel & grace settings", Toast.LENGTH_SHORT).show()
        }

        binding.copyPanelUrlButton.setOnClickListener {
            val url = MonitorService.currentPanelUrl
            if (url.isNullOrBlank()) {
                Toast.makeText(this, "Panel URL not active yet", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Tailscale Web Panel URL", url))
            Toast.makeText(this, "Copied $url", Toast.LENGTH_SHORT).show()
        }

        binding.testEnableButton.setOnClickListener {
            if (prefs.runAsExitNodeMode) {
                TailscaleController.connectVpn(this)
                Toast.makeText(this, "Sent CONNECT_VPN (running this device as exit node)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val node = prefs.exitNodeName.trim()
            if (node.isEmpty()) {
                Toast.makeText(this, "Enter a remote exit node name first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (prefs.connectVpnOnTrigger) {
                TailscaleController.connectVpn(this)
            }
            TailscaleController.setExitNode(this, node)
            Toast.makeText(this, "Sent enable intent for $node", Toast.LENGTH_SHORT).show()
        }

        binding.testDisableButton.setOnClickListener {
            if (prefs.runAsExitNodeMode) {
                TailscaleController.disconnectVpn(this)
                Toast.makeText(this, "Sent DISCONNECT_VPN (stopped device exit node)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TailscaleController.setExitNode(this, "")
            if (prefs.disconnectVpnOnExit) {
                TailscaleController.disconnectVpn(this)
            }
            Toast.makeText(this, "Sent disable exit node intent", Toast.LENGTH_SHORT).show()
        }

        binding.dndSettingsButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            startActivitySafe(intent, "Open Settings -> Apps -> Special app access -> Do Not Disturb access")
        }

        binding.appInfoButton.setOnClickListener {
            openAppDetails(packageName)
        }

        binding.tailscaleInfoButton.setOnClickListener {
            if (TailscaleController.isTailscaleInstalled(this)) {
                openAppDetails("com.tailscale.ipn")
            } else {
                Toast.makeText(this, "Tailscale (com.tailscale.ipn) is not installed", Toast.LENGTH_SHORT).show()
            }
        }

        binding.tailscaleAdminButton.setOnClickListener {
            startActivitySafe(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://login.tailscale.com/admin/machines")),
                "Open https://login.tailscale.com/admin/machines in your browser"
            )
        }

        binding.checkUpdateButton.setOnClickListener {
            checkForGitHubUpdate()
        }
    }

    private fun saveNumericInputs(showValidationToast: Boolean): Boolean {
        val graceText = binding.graceMinutesInput.text?.toString()?.trim().orEmpty()
        val grace = graceText.toIntOrNull()
        if (grace == null || grace !in 0..120) {
            if (showValidationToast) {
                Toast.makeText(this, "Grace period must be 0 to 120 minutes", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val minBattText = binding.minBatteryPercentInput.text?.toString()?.trim().orEmpty()
        val minBatt = minBattText.toIntOrNull()
        if (minBatt == null || minBatt !in 0..100) {
            if (showValidationToast) {
                Toast.makeText(this, "Minimum battery % must be 0 to 100", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val portText = binding.webPanelPortInput.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            if (showValidationToast) {
                Toast.makeText(this, "Panel port must be 1024 to 65535", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val pctText = binding.chargeAlertPercentInput.text?.toString()?.trim().orEmpty()
        val pct = pctText.toIntOrNull()
        if (pct == null || pct !in 50..100) {
            if (showValidationToast) {
                Toast.makeText(this, "Target charge % must be 50 to 100", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        prefs.exitNodeGraceMinutes = grace
        prefs.minBatteryPercent = minBatt
        prefs.webPanelPort = port
        prefs.chargeAlertPercent = pct
        return true
    }

    private fun reconcileServiceState() {
        if (prefs.shouldRunService) {
            requestNotificationPermissionIfNeeded()
            if (MonitorService.isServiceRunning) {
                MonitorService.refresh(this)
            } else {
                MonitorService.start(this)
            }
        } else {
            MonitorService.stop(this)
        }
        binding.root.postDelayed({ refreshStatusTexts() }, 250L)
    }

    private fun refreshStatusTexts() {
        val url = MonitorService.currentPanelUrl
        val err = MonitorService.lastServerError
        binding.panelStatusText.text = when {
            !prefs.webPanelEnabled -> "Panel disabled"
            url != null -> "Listening on $url"
            err != null -> "Waiting: $err"
            else -> "Starting service..."
        }
        binding.copyPanelUrlButton.isEnabled = url != null

        val nm = getSystemService(NotificationManager::class.java)
        val dndGranted = nm?.isNotificationPolicyAccessGranted == true
        binding.dndStatusText.text = if (dndGranted) {
            "DND Access (for Silent mode): Granted"
        } else {
            "DND Access (for Silent mode): Not granted"
        }

        val termuxInstalled = TermuxController.isTermuxInstalled(this)
        val termuxPerm = TermuxController.hasRunCommandPermission(this)
        binding.termuxStatusText.text = when {
            !termuxInstalled -> "Termux SSH: Termux not installed (optional)"
            !termuxPerm -> "Termux SSH: Installed — grant 'Run commands in Termux environment' in App Settings"
            else -> "Termux SSH: Ready (ensure openssh + allow-external-apps=true)"
        }

        val currentVer = GitHubUpdater.getCurrentVersionName(this)
        binding.versionText.text = "Version: v$currentVer (manual GitHub update check only)"
    }

    private fun checkForGitHubUpdate() {
        val currentVer = GitHubUpdater.getCurrentVersionName(this)
        binding.checkUpdateButton.isEnabled = false
        binding.checkUpdateButton.text = "Checking GitHub..."

        Thread {
            val result = GitHubUpdater.checkForUpdate(currentVer)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.checkUpdateButton.isEnabled = true
                binding.checkUpdateButton.text = "Check for GitHub Update"

                if (result.error != null) {
                    Toast.makeText(this, "Update check failed: ${result.error}", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }

                if (result.updateAvailable && result.latestVersion != null) {
                    val notesPreview = result.releaseNotes.take(400).ifBlank { "New release available on GitHub." }
                    val builder = AlertDialog.Builder(this)
                        .setTitle("Update Available (${result.latestVersion})")
                        .setMessage("Current: v${result.currentVersion}\nLatest: ${result.latestVersion}\n\n$notesPreview")
                        .setNegativeButton("Later", null)
                        .setNeutralButton("View Release") { _, _ ->
                            startActivitySafe(
                                Intent(Intent.ACTION_VIEW, Uri.parse(result.releasePageUrl)),
                                "Could not open browser"
                            )
                        }
                    val apkUrl = result.apkDownloadUrl
                    if (apkUrl != null) {
                        builder.setPositiveButton("Download APK") { _, _ ->
                            startActivitySafe(
                                Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)),
                                "Could not open APK download link"
                            )
                        }
                    }
                    builder.show()
                } else {
                    Toast.makeText(
                        this,
                        "You're up to date (v${result.currentVersion})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }

    private fun openAppDetails(targetPackage: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$targetPackage")
        }
        startActivitySafe(intent, "Could not open app settings")
    }

    private fun startActivitySafe(intent: Intent, fallbackMsg: String) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, fallbackMsg, Toast.LENGTH_LONG).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
