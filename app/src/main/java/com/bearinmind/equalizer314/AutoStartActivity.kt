package com.bearinmind.equalizer314

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bearinmind.equalizer314.audio.AutoStart
import com.bearinmind.equalizer314.audio.DeviceIdentity
import com.bearinmind.equalizer314.audio.EqService
import com.bearinmind.equalizer314.state.AutoStartPrefs
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.state.HrirLibrary
import com.bearinmind.equalizer314.ui.PresetDropdownAdapter
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONObject

/** Auto-start screen: which devices turn the equalizer (with which preset) and virtual surround on when they connect, plus the permissions that decide how much of that Android lets happen without a tap. */
class AutoStartActivity : AppCompatActivity() {

    private lateinit var eqPrefs: EqPreferencesManager
    private lateinit var auto: AutoStartPrefs
    private lateinit var body: View
    private lateinit var devicesBox: LinearLayout
    private lateinit var devicesEmpty: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var autoSwitchWarning: TextView

    /** Per-row "re-read what depends on other settings" hooks (preset visibility, the 3.5 mm hint). */
    private val rowSyncers = mutableListOf<() -> Unit>()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshDevices()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auto_start)
        eqPrefs = EqPreferencesManager(this)
        auto = AutoStartPrefs(this)

        findViewById<ImageButton>(R.id.autoStartBackButton).setOnClickListener { finish() }
        body = findViewById(R.id.autoStartBody)
        devicesBox = findViewById(R.id.autoStartDevices)
        devicesEmpty = findViewById(R.id.autoStartDevicesEmpty)
        setupBox = findViewById(R.id.autoStartSetup)
        autoSwitchWarning = findViewById(R.id.autoStartAutoSwitchWarning)
        autoSwitchWarning.setOnClickListener {
            eqPrefs.setDeviceAutoSwitchEnabled(true)
            syncOptions()
        }

        bindSwitchCard(R.id.autoStartMasterCard, R.id.autoStartMasterSwitch, { auto.enabled }) { on ->
            auto.enabled = on
            // First things Android will ask for anyway — ask while the user is looking at the switch.
            if (on) requestMissing(basePermissions())
        }
        bindSwitchCard(R.id.autoStartStopCard, R.id.autoStartStopSwitch, { auto.stopOnDisconnect }) { auto.stopOnDisconnect = it }
        bindSwitchCard(R.id.autoStartReadyCard, R.id.autoStartReadySwitch, { auto.stayReady }) { auto.stayReady = it }
    }

    override fun onStart() {
        super.onStart()
        // Fires once right away with everything connected, which builds the device list.
        getSystemService(AudioManager::class.java)
            ?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
    }

    override fun onResume() {
        super.onResume()
        // Back from a system settings page: permissions may have changed.
        refreshDevices()
        refreshSetup()
        syncOptions()
    }

    override fun onStop() {
        super.onStop()
        getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(deviceCallback)
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
    }

    // ---- Option cards ----

    private fun bindSwitchCard(cardId: Int, switchId: Int, get: () -> Boolean, set: (Boolean) -> Unit) {
        val switch = findViewById<MaterialSwitch>(switchId)
        switch.isChecked = get()
        switch.setOnCheckedChangeListener { _, checked ->
            set(checked)
            onSettingsChanged()
        }
        findViewById<View>(cardId).setOnClickListener { switch.toggle() }
    }

    /** Any option or trigger changed: let the background side catch up, then re-read what depends on it. */
    private fun onSettingsChanged() {
        AutoStart.markCurrentHandled(this)
        AutoStart.syncStandby(this)
        syncOptions()
        rowSyncers.forEach { it() }
        refreshSetup()
    }

    private fun syncOptions() {
        // Dimmed, not locked: devices can be set up before the master switch goes on.
        body.alpha = if (auto.enabled) 1f else 0.45f
        autoSwitchWarning.visibility =
            if (!eqPrefs.getDeviceAutoSwitchEnabled() && auto.eqTriggers().isNotEmpty()) View.VISIBLE else View.GONE
    }

    // ---- Devices ----

    private fun refreshDevices() {
        val connected = HashSet<String>()
        getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { d ->
            if (!d.isSink) return@forEach
            val key = DeviceIdentity.keyOf(d) ?: return@forEach
            connected += key
            eqPrefs.rememberSeenDevice(key, DeviceIdentity.labelOf(this, d))
        }
        // The phone's own speaker never "connects".
        val seen = eqPrefs.getAllSeenDevices().filter { !it.first.startsWith("SPEAKER") }
        // Connected first, then the order chosen on the Audio Output screen, then the rest by name.
        val order = eqPrefs.getDevicesOrder()
        val sorted = seen.sortedWith(
            compareBy<Pair<String, String>> { it.first !in connected }
                .thenBy { order.indexOf(it.first).let { i -> if (i < 0) Int.MAX_VALUE else i } }
                .thenBy { it.second.lowercase() }
        )
        rowSyncers.clear()
        devicesBox.removeAllViews()
        for ((key, label) in sorted) {
            val row = layoutInflater.inflate(R.layout.item_auto_start_device, devicesBox, false)
            bindDevice(row, key, label, key in connected)
            devicesBox.addView(row)
        }
        devicesEmpty.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun bindDevice(row: View, key: String, label: String, connected: Boolean) {
        row.findViewById<TextView>(R.id.autoDeviceName).text = label
        row.findViewById<TextView>(R.id.autoDeviceKey).text = DeviceIdentity.displayKey(this, key)
        row.findViewById<View>(R.id.autoDeviceConnected).visibility = if (connected) View.VISIBLE else View.GONE

        val eqSwitch = row.findViewById<MaterialSwitch>(R.id.autoDeviceEqSwitch)
        val vsSwitch = row.findViewById<MaterialSwitch>(R.id.autoDeviceVsSwitch)
        val presetLayout = row.findViewById<TextInputLayout>(R.id.autoDevicePresetLayout)
        val hint = row.findViewById<TextView>(R.id.autoDeviceHint)

        eqSwitch.isChecked = key in auto.eqTriggers()
        vsSwitch.isChecked = key in auto.vsTriggers()
        // Virtual surround itself needs Android 10.
        vsSwitch.isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val sync = {
            presetLayout.visibility = if (eqSwitch.isChecked) View.VISIBLE else View.GONE
            // No broadcast announces a 3.5 mm plug to a closed app.
            val needsStandby = key.startsWith("WIRED") && (eqSwitch.isChecked || vsSwitch.isChecked) && !auto.stayReady
            hint.text = getString(R.string.auto_start_wired_hint)
            hint.visibility = if (needsStandby) View.VISIBLE else View.GONE
        }
        rowSyncers += sync
        sync()

        eqSwitch.setOnCheckedChangeListener { _, checked ->
            auto.setEqTrigger(key, checked)
            onSettingsChanged()
        }
        vsSwitch.setOnCheckedChangeListener { _, checked ->
            auto.setVsTrigger(key, checked)
            if (checked) requestMissing(arrayOf(Manifest.permission.RECORD_AUDIO))
            onSettingsChanged()
        }
        row.findViewById<View>(R.id.autoDeviceEqRow).setOnClickListener { eqSwitch.toggle() }
        row.findViewById<View>(R.id.autoDeviceVsRow).setOnClickListener { if (vsSwitch.isEnabled) vsSwitch.toggle() }

        bindPreset(presetLayout, row.findViewById(R.id.autoDevicePresetDropdown), key, label)
    }

    /** The preset to load for this device — the very binding the Audio Output screen edits. */
    private fun bindPreset(layout: TextInputLayout, dropdown: MaterialAutoCompleteTextView, key: String, label: String) {
        val names = listCustomPresetNames()
        val binding = eqPrefs.getDeviceBinding(key)
        val entries = mutableListOf(PresetDropdownAdapter.Entry(getString(R.string.preset_none), null))
        names.forEach { entries += PresetDropdownAdapter.Entry(it, loadPresetJson(it)) }
        dropdown.setText(
            when {
                binding == null -> getString(R.string.preset_none)
                binding.presetName == EqPreferencesManager.DEVICE_PRESET_DISABLED -> getString(R.string.disable_eq)
                binding.presetName !in names -> getString(R.string.preset_missing, binding.presetName)
                else -> binding.presetName
            },
            false,
        )
        dropdown.setAdapter(PresetDropdownAdapter(this, entries))
        // The dropdown itself takes no touches (see DropdownAutoCompleteTextView); the box opens and closes it.
        var lastDismissAt = 0L
        dropdown.setOnDismissListener { lastDismissAt = System.currentTimeMillis() }
        layout.setOnClickListener {
            // The outside-tap that just closed the popup lands here too — don't reopen it.
            if (System.currentTimeMillis() - lastDismissAt < 300) {
                lastDismissAt = 0L
                return@setOnClickListener
            }
            if (dropdown.isPopupShowing) dropdown.dismissDropDown() else dropdown.showDropDown()
        }
        dropdown.setOnItemClickListener { _, _, position, _ ->
            if (position == 0) eqPrefs.removeDeviceBinding(key)
            else eqPrefs.saveDeviceBinding(EqPreferencesManager.Binding(key, label, entries[position].displayName))
            // A running service re-applies the binding if this is the device in use.
            sendBroadcast(
                Intent(EqService.ACTION_REAPPLY_DEVICE_BINDING)
                    .setPackage(packageName)
                    .putExtra(EqService.EXTRA_BINDING_KEY, key)
            )
            dropdown.clearFocus()
        }
    }

    private fun listCustomPresetNames(): List<String> =
        // Only String values are presets — the file also holds a `preset_names` StringSet.
        getSharedPreferences("custom_presets", MODE_PRIVATE).all
            .filter { (k, v) -> k.startsWith("preset_") && v is String }
            .keys.map { it.removePrefix("preset_") }.sorted()

    private fun loadPresetJson(name: String): JSONObject? =
        runCatching { getSharedPreferences("custom_presets", MODE_PRIVATE).getString("preset_$name", null) }
            .getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    // ---- Setup: what Android needs granted, and what each grant buys ----

    private fun refreshSetup() {
        setupBox.removeAllViews()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            addPermissionRow(R.string.auto_start_perm_bt_title, R.string.auto_start_perm_bt_desc, Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addPermissionRow(R.string.auto_start_perm_notif_title, R.string.auto_start_perm_notif_desc, Manifest.permission.POST_NOTIFICATIONS)
        }
        addSetupRow(
            getString(R.string.auto_start_perm_overlay_title), getString(R.string.auto_start_perm_overlay_desc),
            granted = Settings.canDrawOverlays(this),
        ) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                openAppSettings()
            }
        }
        // The virtual surround rows only once a device uses it.
        if (auto.vsTriggers().isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        addPermissionRow(R.string.auto_start_perm_record_title, R.string.auto_start_perm_record_desc, Manifest.permission.RECORD_AUDIO)
        val hrir = eqPrefs.getVirtualSurroundHrir()?.takeIf { HrirLibrary.exists(this, it) }
        addSetupRow(
            getString(R.string.auto_start_vs_hrir_title), hrir ?: getString(R.string.auto_start_vs_hrir_none),
            granted = null,
        ) {
            startActivity(Intent(this, ExperimentalActivity::class.java))
            overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
        }
        val command = "adb shell appops set $packageName PROJECT_MEDIA allow"
        addSetupRow(
            getString(R.string.auto_start_vs_consent_title), getString(R.string.auto_start_vs_consent_desc),
            granted = null, code = command,
        ) {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("adb", command))
            Toast.makeText(this, getString(R.string.adb_command_copied), Toast.LENGTH_SHORT).show()
        }
    }

    private fun addPermissionRow(title: Int, desc: Int, permission: String) =
        addSetupRow(getString(title), getString(desc), granted = hasPermission(permission)) { requestMissing(arrayOf(permission)) }

    /** [granted] null = not a permission: the whole row is the button. */
    private fun addSetupRow(title: String, desc: String, granted: Boolean?, code: String? = null, action: () -> Unit) {
        val row = layoutInflater.inflate(R.layout.item_auto_start_setup, setupBox, false)
        row.findViewById<TextView>(R.id.autoSetupTitle).text = title
        row.findViewById<TextView>(R.id.autoSetupDesc).text = desc
        if (code != null) row.findViewById<TextView>(R.id.autoSetupCode).apply {
            text = code
            visibility = View.VISIBLE
        }
        when (granted) {
            true -> row.findViewById<View>(R.id.autoSetupState).visibility = View.VISIBLE
            false -> row.findViewById<MaterialButton>(R.id.autoSetupButton).apply {
                visibility = View.VISIBLE
                setOnClickListener { action() }
            }
            null -> {
                row.isClickable = true
                row.isFocusable = true
                row.setOnClickListener { action() }
            }
        }
        setupBox.addView(row)
    }

    private fun hasPermission(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun basePermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    private var askedAt = 0L

    private fun requestMissing(permissions: Array<String>) {
        val missing = permissions.filter { !hasPermission(it) }
        if (missing.isEmpty()) return
        askedAt = android.os.SystemClock.elapsedRealtime()
        requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        // Refused for good ("don't ask again"): Android answers at once without showing a dialog, and only its settings page can grant it.
        val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
        val noDialog = android.os.SystemClock.elapsedRealtime() - askedAt < 400
        if (denied && noDialog && permissions.size == 1) openAppSettings()
        refreshSetup()
        // Bluetooth names and addresses read differently once the permission is in.
        refreshDevices()
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {}
    }

    companion object {
        private const val REQ_PERMISSIONS = 310
    }
}
