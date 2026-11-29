package com.bearinmind.equalizer314.audio

import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import androidx.core.content.IntentCompat
import com.bearinmind.equalizer314.state.AutoStartPrefs

/**
 * Auto-start's wake-up with the app closed: Bluetooth link / audio-profile changes and USB attach / detach are
 * among the few broadcasts Android still delivers to a manifest receiver. It only says "something changed" —
 * [AutoStart.wake] then reads the real audio output, so the match uses the same device keys the settings store.
 * A 3.5 mm plug sends no such broadcast; that needs a live process (see [AutoStart.syncWatcher], "Stay ready").
 */
class DeviceConnectReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val p = AutoStartPrefs(context)
        if (!p.enabled || !p.hasTriggers()) return
        val action = intent.action ?: return
        val usb = action == UsbManager.ACTION_USB_DEVICE_ATTACHED || action == UsbManager.ACTION_USB_DEVICE_DETACHED
        val kind = if (usb) "USB" else "BT"
        // Nothing of this kind is a trigger, and none is what auto-start last acted on: not ours.
        if (!p.hasTriggerOfKind(kind) && p.handledKey?.startsWith(kind) != true) return

        val connected = when (action) {
            ACTION_ACL_CONNECTED -> true
            ACTION_ACL_DISCONNECTED -> false
            ACTION_A2DP_STATE, ACTION_LE_AUDIO_STATE ->
                when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTED -> true
                    BluetoothProfile.STATE_DISCONNECTED -> false
                    else -> return   // connecting / disconnecting
                }
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                // Keyboards, drives and the like attach too.
                val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (device != null && !hasAudioInterface(device)) return
                true
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> false
            else -> return
        }
        Log.d(TAG, "$action — following the audio output")
        val pending = goAsync()
        AutoStart.wake(
            context,
            if (connected) AutoStart.CONNECT_WINDOW_MS else AutoStart.SETTLE_WINDOW_MS,
        ) { runCatching { pending.finish() } }
    }

    private fun hasAudioInterface(device: UsbDevice): Boolean =
        (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }

    companion object {
        private const val TAG = "DeviceConnectReceiver"
        // Literals: the BluetoothDevice / BluetoothA2dp / BluetoothLeAudio constants, without pulling those classes in.
        private const val ACTION_ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
        private const val ACTION_ACL_DISCONNECTED = "android.bluetooth.device.action.ACL_DISCONNECTED"
        private const val ACTION_A2DP_STATE = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_LE_AUDIO_STATE = "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED"
    }
}
