package com.bearinmind.equalizer314.audio

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bearinmind.equalizer314.AutoStartActivity
import com.bearinmind.equalizer314.R
import com.bearinmind.equalizer314.VirtualSurroundAutoStartActivity
import com.bearinmind.equalizer314.state.AutoStartPrefs
import com.bearinmind.equalizer314.state.EqPreferencesManager
import com.bearinmind.equalizer314.state.HrirLibrary

/**
 * Auto-start: when a chosen output device becomes the active output, turn the equalizer and/or virtual surround on.
 * Wake-ups come from [DeviceConnectReceiver] (Bluetooth / USB, app closed), a process-wide device watcher, and
 * EqService's routing monitor; all of them end in [onRouteObserved], which fires once per connection.
 * Turning things off again is done by the two services themselves, each for what auto-start turned on.
 */
object AutoStart {

    private const val TAG = "AutoStart"
    private const val CHANNEL_ID = "auto_start_channel"
    private const val NOTIF_EQ = 41
    private const val NOTIF_VS = 42
    /** Request code of the prompt's "Allow" action (not a notification of its own). */
    private const val REQ_OVERLAY = 43
    /** AppOpsManager.OPSTR_PROJECT_MEDIA, which the SDK doesn't publish. */
    private const val OP_PROJECT_MEDIA = "android:project_media"
    private const val POLL_MS = 500L
    /** A Bluetooth audio route appears a few seconds after the link; stays under the 10 s a broadcast receiver may run. */
    const val CONNECT_WINDOW_MS = 8000L
    /** Everything else: the output is already there, or just went away. */
    const val SETTLE_WINDOW_MS = 3000L
    /** A prompt nobody tapped goes away by itself. */
    private const val PROMPT_TIMEOUT_MS = 10 * 60_000L
    /** How long a directly launched consent screen has to show up before the tap-to-start notification replaces it. */
    private const val LAUNCH_CHECK_MS = 2500L

    private val handler = Handler(Looper.getMainLooper())
    private var pollUntil = 0L
    private var polling = false
    private var watcher: AudioDeviceCallback? = null

    /** Key + label of the output media plays on right now; null when it is one we don't track. */
    fun routedOutput(context: Context): Pair<String, String>? {
        val d = AudioRoutingMonitor.currentOutput(context) ?: return null
        val key = DeviceIdentity.keyOf(d) ?: return null
        return key to DeviceIdentity.labelOf(context, d)
    }

    /** Something connected or disconnected: follow the active output for [windowMs]; [onDone] runs when that time is up. Main thread. */
    fun wake(context: Context, windowMs: Long, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext
        if (onDone != null) handler.postDelayed(onDone, windowMs)
        pollUntil = maxOf(pollUntil, SystemClock.elapsedRealtime() + windowMs)
        if (polling) return
        polling = true
        handler.post(object : Runnable {
            override fun run() {
                // A running service follows the route with its own monitor and reports here itself.
                if (EqService.instance == null) {
                    routedOutput(app)?.let { (key, label) -> onRouteObserved(app, key, label) }
                }
                if (SystemClock.elapsedRealtime() < pollUntil) handler.postDelayed(this, POLL_MS) else polling = false
            }
        })
    }

    /** The active output is [key]: act once when a trigger device becomes it. Main thread. */
    fun onRouteObserved(context: Context, key: String, label: String) {
        val p = AutoStartPrefs(context)
        if (!p.enabled || p.isHandled(key, label)) return
        val eq = p.isEqTrigger(key, label)
        val vs = p.isVsTrigger(key, label)
        if (!eq && !vs) {
            // The trigger device is gone: so is the reason for a prompt nobody tapped.
            if (p.handledKey != null) {
                p.handledKey = null
                cancelPrompts(context)
            }
            return
        }
        cancelPrompts(context)
        p.handledKey = key
        Log.d(TAG, "Trigger device '$label' is the active output (eq=$eq, vs=$vs)")
        if (eq) startEq(context, key, label)
        if (vs) startVs(context, label)
    }

    /** Switched on in the settings while that device is the output: start now, as if it had just connected, instead of waiting for its next connection. */
    fun startNow(context: Context, eq: Boolean, vs: Boolean) {
        val p = AutoStartPrefs(context)
        if (!p.enabled) return
        val (key, label) = routedOutput(context) ?: return
        val startEq = eq && p.isEqTrigger(key, label)
        val startVs = vs && p.isVsTrigger(key, label)
        if (!startEq && !startVs) return
        p.handledKey = key
        if (startEq) startEq(context, key, label)
        if (startVs) startVs(context, label)
    }

    /** Settings replaced or switched off as a whole: the device in use right now counts as handled, so nothing fires for it at some later wake-up. */
    fun markCurrentHandled(context: Context) {
        val p = AutoStartPrefs(context)
        val now = routedOutput(context)
        p.handledKey = now?.first?.takeIf { p.enabled && (p.isEqTrigger(it, now.second) || p.isVsTrigger(it, now.second)) }
        if (!p.enabled) p.eqSession = false
    }

    private fun startEq(context: Context, key: String, label: String) {
        if (EqService.isDpRunning) return
        // Bound to "Disable EQ": no equalizer on this device, by the user's own choice.
        val binding = EqPreferencesManager(context).getDeviceBindingSmart(key, label)
        if (binding?.presetName == EqPreferencesManager.DEVICE_PRESET_DISABLED) return
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, EqService::class.java).setAction(EqService.ACTION_DEVICE_AUTO_START)
            )
        } catch (e: Exception) {
            // Android 12+ refuses a background start without an exemption: drive a live service directly, else ask for a tap.
            Log.w(TAG, "EQ start refused (${e.javaClass.simpleName})")
            val service = EqService.instance
            if (service != null) service.deviceAutoStart() else notifyEqPrompt(context, label)
        }
    }

    /** What keeps virtual surround from starting, as a string resource; null when it can start. */
    fun vsProblem(context: Context): Int? {
        val prefs = EqPreferencesManager(context)
        return when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> R.string.vs_needs_android_10
            !HrirConvolver.available -> R.string.vs_engine_unavailable
            !HrirLibrary.exists(context, prefs.getVirtualSurroundHrir()) -> R.string.vs_choose_hrir_first
            prefs.getAudioRoutingMode() == 1 -> R.string.vs_needs_system_wide
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                R.string.vs_needs_record_permission
            else -> null
        }
    }

    private fun startVs(context: Context, label: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || VirtualSurroundService.isRunning) return
        val problem = vsProblem(context)
        if (problem != null) {
            Log.w(TAG, "Virtual surround not started: ${context.getString(problem)}")
            notifyVs(context, context.getString(R.string.auto_start_vs_failed), context.getString(problem), settingsIntent(context))
            return
        }
        // Consent granted over adb: the hop passes unseen, so it is always tried first — canStartActivities only knows the
        // cases the app can check for itself. Without the grant a system prompt comes up, which is left to where it is known to work.
        if (!consentPreGranted(context) && !canStartActivities(context)) {
            notifyVsPrompt(context, label)
            return
        }
        val asked = SystemClock.elapsedRealtime()
        try {
            context.startActivity(VirtualSurroundAutoStartActivity.intent(context, fromTap = false))
        } catch (e: Exception) {
            Log.w(TAG, "Consent screen launch failed", e)
        }
        // A blocked background launch fails without an error — fall back to the notification.
        handler.postDelayed({
            if (VirtualSurroundAutoStartActivity.launchedAt < asked && !VirtualSurroundService.isRunning) notifyVsPrompt(context, label)
        }, LAUNCH_CHECK_MS)
    }

    /** Android's "Start recording?" consent is granted for good (the PROJECT_MEDIA app-op, set over adb): asking for it returns at once, with nothing shown. */
    fun consentPreGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        // Throws for an op name this Android doesn't know.
        return runCatching {
            ops.unsafeCheckOpNoThrow(OP_PROJECT_MEDIA, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    /** Android lets an app open a screen by itself only while it is on screen or holds "Display over other apps". */
    private fun canStartActivities(context: Context): Boolean {
        if (Settings.canDrawOverlays(context)) return true
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    // ---- Standby + process-wide watcher ----

    /** Auto-start is switched on and has a device to act on. While it is, the EQ notification is only up while the EQ is on. */
    fun active(context: Context): Boolean = AutoStartPrefs(context).let { it.enabled && it.hasTriggers() }

    /** "Stay ready": the EQ service keeps running while off, so its routing monitor sees every output. */
    fun standbyWanted(context: Context): Boolean =
        AutoStartPrefs(context).let { it.enabled && it.stayReady && it.hasTriggers() }

    /** Settings changed, app opened or boot: bring the standby service up, or let a running one end its standby. */
    fun syncStandby(context: Context) {
        syncWatcher(context)
        if (!standbyWanted(context)) {
            EqService.instance?.onAutoStartChanged()
            return
        }
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, EqService::class.java).setAction(EqService.ACTION_AUTO_STANDBY)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Standby start refused (${e.javaClass.simpleName}) — next app open retries")
        }
    }

    /** Watches outputs for as long as the process lives, whatever keeps it alive; covers plugs no broadcast announces (3.5 mm). */
    fun syncWatcher(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AudioManager::class.java) ?: return
        val want = active(app)
        val current = watcher
        if (want && current == null) {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (addedDevices?.any { it.isSink } == true) wake(app, SETTLE_WINDOW_MS)
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (removedDevices?.any { it.isSink } == true) wake(app, SETTLE_WINDOW_MS)
                }
            }
            am.registerAudioDeviceCallback(cb, handler)
            watcher = cb
        } else if (!want && current != null) {
            am.unregisterAudioDeviceCallback(current)
            watcher = null
        }
    }

    // ---- Notifications: a tap stands in wherever Android won't let the app start by itself ----

    private fun channel(context: Context): NotificationManager? {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.auto_start), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.auto_start_channel_desc)
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
        return nm
    }

    private fun prompt(context: Context, title: String, text: String, tap: PendingIntent, action: NotificationCompat.Action? = null) =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_equalizer)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(PROMPT_TIMEOUT_MS)
            .apply { if (action != null) addAction(action) }
            .build()

    fun notifyEqPrompt(context: Context, label: String) {
        val nm = channel(context) ?: return
        val start = Intent(context, EqService::class.java).setAction(EqService.ACTION_DEVICE_AUTO_START)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val tap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, NOTIF_EQ, start, flags)
        } else {
            PendingIntent.getService(context, NOTIF_EQ, start, flags)
        }
        nm.notify(
            NOTIF_EQ,
            prompt(context, context.getString(R.string.auto_start_prompt_title, label), context.getString(R.string.auto_start_prompt_eq), tap),
        )
    }

    private fun notifyVsPrompt(context: Context, label: String) {
        // With the consent granted over adb, the tap only stands in for "Display over other apps": say so, with the way there.
        val overlayMissing = consentPreGranted(context) && !Settings.canDrawOverlays(context)
        notifyVs(
            context,
            context.getString(R.string.auto_start_prompt_title, label),
            context.getString(if (overlayMissing) R.string.auto_start_prompt_vs_overlay else R.string.auto_start_prompt_vs),
            VirtualSurroundAutoStartActivity.intent(context, fromTap = true),
            if (overlayMissing) overlayAction(context) else null,
        )
    }

    private fun notifyVs(context: Context, title: String, text: String, open: Intent, action: NotificationCompat.Action? = null) {
        val nm = channel(context) ?: return
        val tap = PendingIntent.getActivity(
            context, NOTIF_VS, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(NOTIF_VS, prompt(context, title, text, tap, action))
    }

    /** "Allow" on the prompt: straight to the system switch for "Display over other apps". */
    private fun overlayAction(context: Context): NotificationCompat.Action {
        val open = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(
            context, REQ_OVERLAY, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action(0, context.getString(R.string.auto_start_allow), tap)
    }

    private fun settingsIntent(context: Context) =
        Intent(context, AutoStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun cancelEqPrompt(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_EQ)
    }

    fun cancelVsPrompt(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_VS)
    }

    private fun cancelPrompts(context: Context) {
        cancelEqPrompt(context)
        cancelVsPrompt(context)
    }
}
