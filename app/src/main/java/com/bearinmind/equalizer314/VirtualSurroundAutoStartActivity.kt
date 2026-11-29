package com.bearinmind.equalizer314

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.bearinmind.equalizer314.audio.AutoStart
import com.bearinmind.equalizer314.audio.VirtualSurroundService
import com.bearinmind.equalizer314.state.AutoStartPrefs

/**
 * See-through hop for auto-started virtual surround. The capture the service runs on needs Android's
 * "start recording?" consent, and only an activity can ask for it — every time, since Android 14 hands
 * out single-use grants. With the PROJECT_MEDIA app-op allowed (adb) Android answers without showing
 * anything, and this passes unseen.
 */
class VirtualSurroundAutoStartActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val giveUp = Runnable {
        // Nobody answered (screen locked, phone in a pocket): take the prompt down rather than leave it for later.
        runCatching { finishActivity(REQ_CONSENT) }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedAt = SystemClock.elapsedRealtime()
        AutoStart.cancelVsPrompt(this)
        // Recreated while the consent prompt is up: its answer still arrives here.
        if (savedInstanceState != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || VirtualSurroundService.isRunning) {
            finish()
            return
        }
        val problem = AutoStart.vsProblem(this)
        if (problem != null) {
            Toast.makeText(this, getString(problem), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            finish()
            return
        }
        // Android 14+: preselect the whole device; a single-app share would capture nothing else.
        val consent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        try {
            startActivityForResult(consent, REQ_CONSENT)
            handler.postDelayed(giveUp, CONSENT_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "consent prompt unavailable", e)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CONSENT) return
        handler.removeCallbacks(giveUp)
        if (resultCode == RESULT_OK && data != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && stillWanted()) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, VirtualSurroundService::class.java)
                        .setAction(VirtualSurroundService.ACTION_START)
                        .putExtra(VirtualSurroundService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(VirtualSurroundService.EXTRA_RESULT_DATA, data)
                        .putExtra(VirtualSurroundService.EXTRA_AUTO_STARTED, true)
                )
            } catch (e: Exception) {
                Log.w(TAG, "virtual surround start refused", e)
            }
        }
        finish()
    }

    /** The answer can come long after the device connected; a tap on the notification is a fresh request either way. */
    private fun stillWanted(): Boolean {
        if (intent.getBooleanExtra(EXTRA_FROM_TAP, false)) return true
        val now = AutoStart.routedOutput(this) ?: return false
        return AutoStartPrefs(this).isVsTrigger(now.first, now.second)
    }

    override fun onDestroy() {
        handler.removeCallbacks(giveUp)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val TAG = "VsAutoStart"
        private const val REQ_CONSENT = 1
        private const val CONSENT_TIMEOUT_MS = 120_000L
        private const val EXTRA_FROM_TAP = "from_tap"

        /** elapsedRealtime of the last time this screen actually came up — tells a blocked background launch from a working one. */
        @Volatile
        var launchedAt = 0L
            private set

        fun intent(context: Context, fromTap: Boolean): Intent =
            Intent(context, VirtualSurroundAutoStartActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_FROM_TAP, fromTap)
    }
}
