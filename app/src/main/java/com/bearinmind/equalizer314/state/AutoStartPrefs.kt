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

    /** Exact key, else the same device under another of its keys; such a match is saved under the new key. */
    private fun matches(pref: String, key: String, label: String): Boolean {
        val set = prefs.getStringSet(pref, null) ?: return false
        if (key in set) return true
        val hit = set.any { sameDevice(it, key, label) }
        if (hit) setTrigger(pref, key, true)
        return hit
    }

    /** The stored key [known] and [key] (named [label]) are one Bluetooth / USB device: a Bluetooth address reads XX:XX:XX:XX:12:34 until the Nearby devices permission is granted, and dual-transport headphones switch address (as in getDeviceBindingSmart). */
    fun sameDevice(known: String, key: String, label: String): Boolean {
        if (known == key) return true
        val kind = DeviceIdentity.kindOf(key) ?: return false
        if (DeviceIdentity.kindOf(known) != kind) return false
        if (DeviceIdentity.sameBluetoothAddress(known, key)) return true
        val alias = DeviceIdentity.aliasName(label) ?: return false
        return DeviceIdentity.aliasName(bindingsPrefs.getString("seen_$known", null))
            ?.equals(alias, ignoreCase = true) == true
    }

    /** Auto-start already acted on this device — also when Android now reports it under another key, which then becomes the remembered one. */
    fun isHandled(key: String, label: String): Boolean {
        val handled = handledKey ?: return false
        if (handled == key) return true
        if (!sameDevice(handled, key, label)) return false
        handledKey = key
        return true
    }

    /** The device stored as [from] is now listed as [to] (EqPreferencesManager.mergeMaskedBluetooth). */
    fun renameDevice(from: String, to: String) {
        val e = prefs.edit()
        for (pref in listOf(KEY_EQ, KEY_VS)) {
            val set = prefs.getStringSet(pref, null) ?: continue
            if (from in set) e.putStringSet(pref, (set - from) + to)
        }
        if (handledKey == from) e.putString(KEY_HANDLED, to)
        e.apply()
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
