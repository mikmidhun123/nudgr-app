package com.nudgr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import java.util.concurrent.Executors

/**
 * Restores sender-owned Play Services geofences automatically after device reboot,
 * APK update, or Location Services toggle without launching foreground services or headless JS.
 */
class NudgrSystemEventReceiver : BroadcastReceiver() {
    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val allowed = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == LocationManager.MODE_CHANGED_ACTION ||
            action == LocationManager.PROVIDERS_CHANGED_ACTION
        if (!allowed) return

        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        executor.execute {
            try {
                NudgrGeofenceManager.rearmFromStore(appCtx, reason = action)
                NudgrDeliveryReceipts.schedule(appCtx)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
