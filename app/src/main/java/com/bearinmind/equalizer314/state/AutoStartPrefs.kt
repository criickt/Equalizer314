package com.bearinmind.equalizer314.state

import android.content.Context
import com.bearinmind.equalizer314.audio.DeviceIdentity

/** Auto-start settings: which output devices turn the equalizer / virtual surround on when they become the active output. Keys are [DeviceIdentity] keys, the same ones the device→preset bindings use. */
class AutoStartPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val bindingsPrefs = context.getSharedPreferences("device_bindings", Context.MODE_PRIVATE)

    /** Master switch. */
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) { prefs.edit().putBoolean("enabled", v).apply() }

    /** Turn off again what auto-start turned on, once no trigger device is the active output. */
    var stopOnDisconnect: Boolean
        get() = prefs.getBoolean("stopOnDisconnect", true)
        set(v) { prefs.edit().putBoolean("stopOnDisconnect", v).apply() }

    /** Keep the (offline) EQ service running so wired and USB outputs are noticed without a wake-up broadcast. */
    var stayReady: Boolean
        get() = prefs.getBoolean("stayReady", false)
        set(v) { prefs.edit().putBoolean("stayReady", v).apply() }

    fun eqTriggers(): Set<String> = prefs.getStringSet(KEY_EQ, null)?.toSet() ?: emptySet()
    fun vsTriggers(): Set<String> = prefs.getStringSet(KEY_VS, null)?.toSet() ?: emptySet()

    fun setEqTrigger(key: String, on: Boolean) = setTrigger(KEY_EQ, key, on)
    fun setVsTrigger(key: String, on: Boolean) = setTrigger(KEY_VS, key, on)

    private fun setTrigger(pref: String, key: String, on: Boolean) {
        val set = (prefs.getStringSet(pref, null) ?: emptySet()).toMutableSet()
        if (on) set.add(key) else set.remove(key)
        prefs.edit().putStringSet(pref, set).apply()
    }

    fun hasTriggers(): Boolean = eqTriggers().isNotEmpty() || vsTriggers().isNotEmpty()

    /** Any trigger of that kind ("BT", "USB", "WIRED") — decides which wake-up broadcasts matter. */
    fun hasTriggerOfKind(prefix: String): Boolean =
        eqTriggers().any { it.startsWith(prefix) } || vsTriggers().any { it.startsWith(prefix) }

    fun isEqTrigger(key: String, label: String): Boolean = matches(KEY_EQ, key, label)
    fun isVsTrigger(key: String, label: String): Boolean = matches(KEY_VS, key, label)

    /** Exact key, else the same Bluetooth/USB device under a new key (dual-transport MACs re-key, as in getDeviceBindingSmart); a name match is saved under the new key. */
    private fun matches(pref: String, key: String, label: String): Boolean {
        val set = prefs.getStringSet(pref, null) ?: return false
        if (key in set) return true
        val bucket = when {
            key.startsWith("BT") -> "BT"
            key.startsWith("USB") -> "USB"
            else -> return false
        }
        val alias = DeviceIdentity.aliasName(label) ?: return false
        val hit = set.any { other ->
            other.startsWith(bucket) &&
                DeviceIdentity.aliasName(bindingsPrefs.getString("seen_$other", null))
                    ?.equals(alias, ignoreCase = true) == true
        }
        if (hit) setTrigger(pref, key, true)
        return hit
    }

    /** Device removed from the lists: drop its triggers too. */
    fun forget(key: String) {
        setEqTrigger(key, false)
        setVsTrigger(key, false)
    }

    /** Trigger device auto-start already acted on; it fires once per time a trigger becomes the active output, so a manual power-off sticks until the device comes back. */
    var handledKey: String?
        get() = prefs.getString(KEY_HANDLED, null)
        set(v) { prefs.edit().apply { if (v == null) remove(KEY_HANDLED) else putString(KEY_HANDLED, v) }.apply() }

    /** The EQ was off when a trigger device connected and auto-start turned it on — the disconnect turns it off again. */
    var eqSession: Boolean
        get() = prefs.getBoolean(KEY_EQ_SESSION, false)
        set(v) { prefs.edit().putBoolean(KEY_EQ_SESSION, v).apply() }

    companion object {
        const val FILE = "auto_start"
        private const val KEY_EQ = "eqTriggers"
        private const val KEY_VS = "vsTriggers"
        const val KEY_HANDLED = "handledKey"
        const val KEY_EQ_SESSION = "eqSession"
    }
}
