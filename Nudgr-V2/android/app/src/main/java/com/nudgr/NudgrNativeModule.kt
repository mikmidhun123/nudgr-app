package com.nudgr

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import java.util.concurrent.Executors

class NudgrNativeModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext) {

    private val bgExecutor = Executors.newSingleThreadExecutor()

    init {
        NudgrNativeBridge.reactContext = reactContext
    }

    override fun getName(): String = "NudgrNativeModule"

    override fun getConstants(): MutableMap<String, Any> = mutableMapOf(
        "installationId" to NudgrDeliveryReceipts.installationId(reactApplicationContext),
        "qaBuild" to BuildConfig.NUDGR_QA_BUILD,
        "ciAuth" to BuildConfig.NUDGR_CI_AUTH,
        "callsChannelId" to NudgrNotificationHelper.CHANNEL_ID,
        "crashReportingEnabled" to (BuildConfig.NUDGR_CRASH_REPORTING && !BuildConfig.DEBUG && !BuildConfig.NUDGR_QA_BUILD)
    )

    @ReactMethod
    fun isNotificationActive(nudgeId: String, promise: Promise) {
        try {
            promise.resolve(NudgrNotificationHelper.isNotificationActive(reactApplicationContext, nudgeId))
        } catch (e: Exception) {
            promise.reject("ERROR", e.message)
        }
    }

    @ReactMethod
    fun showIncomingNotification(
        nudgeId: String,
        triggerId: String,
        senderName: String,
        message: String,
        recipientUid: String,
        expiresAt: Double,
        promise: Promise
    ) {
        try {
            promise.resolve(
                NudgrNotificationHelper.showIncomingNotification(
                    reactApplicationContext, nudgeId, triggerId, senderName, message, recipientUid, expiresAt.toLong()
                )
            )
        } catch (e: Exception) {
            promise.reject("NOTIFICATION_FAILED", e.message)
        }
    }

    @ReactMethod
    fun recordIncoming(
        nudgeId: String,
        triggerId: String,
        senderName: String,
        recipientUid: String,
        expiresAt: Double,
        promise: Promise
    ) {
        if (!NudgrIncomingPolicy.accepts(recipientUid, com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid, expiresAt.toLong())) {
            promise.reject("ACCOUNT_OR_EXPIRY", "Incoming call is no longer active for this account.")
            return
        }
        promise.resolve(
            NudgrIncomingState.receivedFromForeground(
                reactApplicationContext, nudgeId, triggerId, senderName, recipientUid, expiresAt.toLong()
            )
        )
    }

    @ReactMethod
    fun getIncomingState(nudgeId: String?, promise: Promise) {
        try {
            val state = NudgrIncomingState.get(reactApplicationContext, nudgeId)
            promise.resolve(state?.let {
                Arguments.createMap().apply {
                    putString("nudgeId", it.optString("nudgeId"))
                    putString("triggerId", it.optString("triggerId"))
                    putString("senderName", it.optString("senderName"))
                    putString("state", it.optString("state"))
                    putString("recipientUid", it.optString("recipientUid"))
                    putDouble("expiresAt", it.optLong("expiresAt").toDouble())
                    putDouble("timestamp", it.optLong("timestamp").toDouble())
                }
            })
        } catch (e: Exception) {
            promise.reject("STATE_FAILED", e.message)
        }
    }

    @ReactMethod
    fun setIncomingState(nudgeId: String, state: String, senderName: String, promise: Promise) {
        NudgrIncomingState.set(reactApplicationContext, nudgeId, state, senderName)
        promise.resolve(true)
    }

    @ReactMethod
    fun getInitialAction(promise: Promise) {
        try {
            val initial = NudgrNativeBridge.getInitialAction(reactApplicationContext)
            if (initial != null) {
                val map = Arguments.createMap().apply {
                    putString("action", initial["action"] as? String ?: "")
                    putString("nudgeId", initial["nudgeId"] as? String ?: "")
                    putString("triggerId", initial["triggerId"] as? String ?: "")
                    putBoolean("startAnswered", initial["startAnswered"] as? Boolean ?: false)
                }
                promise.resolve(map)
            } else {
                promise.resolve(null)
            }
        } catch (e: Exception) {
            promise.reject("ERROR", e.message)
        }
    }

    @ReactMethod
    fun clearInitialAction(promise: Promise) {
        NudgrNativeBridge.clearInitialAction(reactApplicationContext)
        promise.resolve(true)
    }

    @ReactMethod
    fun dismissNotification(nudgeId: String, promise: Promise) {
        try {
            NudgrNotificationHelper.cancelNotification(reactApplicationContext, nudgeId)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERROR", e.message)
        }
    }

    @ReactMethod
    fun startSystemRingtone(promise: Promise) {
        try {
            promise.resolve(NudgrRingtonePlayer.start(reactApplicationContext))
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun stopSystemRingtone(promise: Promise) {
        NudgrRingtonePlayer.stop()
        promise.resolve(true)
    }

    @ReactMethod
    fun setLockscreenAllowed(allowed: Boolean, promise: Promise) {
        reactApplicationContext.currentActivity?.runOnUiThread {
            (reactApplicationContext.currentActivity as? MainActivity)?.allowIncomingOnLockscreen(allowed)
        }
        promise.resolve(true)
    }

    @ReactMethod
    fun flushReceipts(promise: Promise) {
        NudgrDeliveryReceipts.schedule(reactApplicationContext)
        promise.resolve(true)
    }

    @ReactMethod
    fun scheduleSenderWakeup(deadline: Double, promise: Promise) {
        // Legacy JS schedule wakeup hook preserved as safe no-op/WorkManager bridge
        if (deadline.toLong() <= 0L) {
            NudgrGeofenceWorker.cancelAllSenderWork(reactApplicationContext)
        }
        promise.resolve(true)
    }

    @ReactMethod
    fun syncSenderGeofences(uid: String, nudgesJson: String, forceReRegister: Boolean, promise: Promise) {
        bgExecutor.execute {
            try {
                val res = NudgrGeofenceManager.syncSenderGeofences(
                    context = reactApplicationContext,
                    expectedUid = uid,
                    nudgesJson = nudgesJson,
                    forceReRegister = forceReRegister,
                    reason = "js_sync"
                )
                promise.resolve(res.toString())
            } catch (e: Exception) {
                promise.reject("GEOFENCE_SYNC_FAILED", e.message)
            }
        }
    }

    @ReactMethod
    fun stopSenderGeofences(uid: String?, reason: String, promise: Promise) {
        bgExecutor.execute {
            try {
                NudgrGeofenceManager.stopAndClearForOwner(reactApplicationContext, uid, reason)
                promise.resolve(true)
            } catch (e: Exception) {
                promise.reject("GEOFENCE_STOP_FAILED", e.message)
            }
        }
    }

    @ReactMethod
    fun evaluateSenderLocation(latitude: Double, longitude: Double, accuracy: Double, promise: Promise) {
        try {
            NudgrGeofenceWorker.enqueueArrival(
                context = reactApplicationContext,
                nudgeIds = emptyList(),
                latitude = latitude,
                longitude = longitude,
                accuracy = accuracy,
                observedAtMs = System.currentTimeMillis(),
                mode = "FOREGROUND_EVAL"
            )
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("EVAL_FAILED", e.message)
        }
    }

    @ReactMethod
    fun removeDeletedNudge(nudgeId: String, promise: Promise) {
        bgExecutor.execute {
            NudgrGeofenceStore.removeDeletedNudge(reactApplicationContext, nudgeId)
            promise.resolve(true)
        }
    }

    @ReactMethod
    fun mergeLegacyInsideRegions(uid: String, regionsJson: String, promise: Promise) {
        bgExecutor.execute {
            NudgrGeofenceStore.mergeLegacyInsideRegions(reactApplicationContext, uid, regionsJson)
            promise.resolve(true)
        }
    }

    @ReactMethod
    fun getGeofenceDiagnostics(promise: Promise) {
        try {
            promise.resolve(NudgrGeofenceManager.getDiagnostics(reactApplicationContext).toString())
        } catch (e: Exception) {
            promise.reject("DIAG_FAILED", e.message)
        }
    }

    @ReactMethod
    fun getSystemReadiness(promise: Promise) {
        try {
            val ctx = reactApplicationContext
            NudgrNotificationHelper.createNotificationChannel(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val notifsEnabled = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
            val callChannel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm?.getNotificationChannel(NudgrNotificationHelper.CHANNEL_ID)
            } else null
            val channelMuted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                (callChannel == null || callChannel.importance == NotificationManager.IMPORTANCE_NONE)
            val callsChannelSilent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                callChannel != null && callChannel.sound == null
            val callsChannelLowImportance = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                callChannel != null && callChannel.importance < NotificationManager.IMPORTANCE_HIGH
            val systemRingtoneTitle = try {
                val actualUri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                if (actualUri == null) {
                    "None (Silent)"
                } else {
                    RingtoneManager.getRingtone(ctx, actualUri)?.getTitle(ctx) ?: "Default phone ringtone"
                }
            } catch (_: Exception) {
                "Default phone ringtone"
            }
            val fullScreenAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                (nm?.canUseFullScreenIntent() == true)
            val batteryUnrestricted = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            val manufacturer = Build.MANUFACTURER ?: ""
            val isAggressiveOem = manufacturer.lowercase().let { m ->
                listOf("vivo", "iqoo", "xiaomi", "redmi", "poco", "oppo", "realme", "oneplus").any { m.contains(it) }
            }

            val map = Arguments.createMap().apply {
                putInt("sdkInt", Build.VERSION.SDK_INT)
                putString("manufacturer", manufacturer)
                putString("model", Build.MODEL ?: "")
                putBoolean("notificationsEnabled", notifsEnabled)
                putString("callsChannelId", NudgrNotificationHelper.CHANNEL_ID)
                putBoolean("callsChannelMuted", channelMuted)
                putBoolean("callsChannelSilent", callsChannelSilent)
                putBoolean("callsChannelLowImportance", callsChannelLowImportance)
                putString("callsChannelSoundUri", callChannel?.sound?.toString() ?: "")
                putString("systemRingtoneTitle", systemRingtoneTitle)
                putInt("callsChannelImportance", callChannel?.importance ?: NotificationManager.IMPORTANCE_HIGH)
                putInt("callsAudioUsage", callChannel?.audioAttributes?.usage ?: 6)
                putBoolean("fullScreenAllowed", fullScreenAllowed)
                putBoolean("batteryUnrestricted", batteryUnrestricted)
                putBoolean("isAggressiveOem", isAggressiveOem)
                putBoolean("hasOemIntent", resolveOemAutostartIntent(ctx) != null)
                putBoolean("wasForceStoppedPreviously", NudgrTraceStore.lastForceStopDetected(ctx))
            }
            promise.resolve(map)
        } catch (e: Exception) {
            promise.reject("READINESS_FAILED", e.message)
        }
    }

    private fun resolveOemAutostartIntent(ctx: Context): Intent? {
        val candidates = listOf(
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
        )
        val pm = ctx.packageManager
        for (cn in candidates) {
            val i = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pm.resolveActivity(i, 0) != null) return i
        }
        return null
    }

    private fun launchSettingsSafely(intent: Intent): Boolean {
        val ctx = reactApplicationContext
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            try {
                val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", ctx.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(appDetails)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    @ReactMethod
    fun openFullScreenIntentSettings(promise: Promise) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = Uri.fromParts("package", reactApplicationContext.packageName, null)
            }
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, reactApplicationContext.packageName)
            }
        }
        promise.resolve(launchSettingsSafely(intent))
    }

    @ReactMethod
    fun openBatteryOptimizationSettings(promise: Promise) {
        // Play-compliant standard settings list (does NOT use restricted ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        promise.resolve(launchSettingsSafely(intent))
    }

    @ReactMethod
    fun openCallChannelSettings(promise: Promise) {
        NudgrNotificationHelper.createNotificationChannel(reactApplicationContext)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, reactApplicationContext.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, NudgrNotificationHelper.CHANNEL_ID)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", reactApplicationContext.packageName, null)
            }
        }
        promise.resolve(launchSettingsSafely(intent))
    }

    @ReactMethod
    fun openOemBackgroundSettings(promise: Promise) {
        val oem = resolveOemAutostartIntent(reactApplicationContext)
        if (oem != null && launchSettingsSafely(oem)) {
            promise.resolve(true)
            return
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", reactApplicationContext.packageName, null)
        }
        promise.resolve(launchSettingsSafely(fallback))
    }

    @ReactMethod
    fun acknowledgeForceStopWarning(promise: Promise) {
        NudgrTraceStore.clearForceStopBanner(reactApplicationContext)
        promise.resolve(true)
    }

    @ReactMethod
    fun scheduleNativeIncomingSelfTest(delaySeconds: Double, senderName: String, message: String, promise: Promise) {
        NudgrReceiverWorkers.scheduleIncomingSelfTest(
            reactApplicationContext,
            delaySeconds.toLong(),
            senderName,
            message
        )
        promise.resolve(true)
    }

    @ReactMethod
    fun recordTrace(stage: String, message: String, detailsJson: String?, promise: Promise) {
        NudgrTraceStore.recordFromJson(reactApplicationContext, stage, message, detailsJson)
        promise.resolve(true)
    }

    @ReactMethod
    fun getTraceEntries(promise: Promise) {
        promise.resolve(NudgrTraceStore.getAllJson(reactApplicationContext))
    }

    @ReactMethod
    fun clearTraceEntries(promise: Promise) {
        NudgrTraceStore.clear(reactApplicationContext)
        promise.resolve(true)
    }

    @ReactMethod
    fun clearAccountState(promise: Promise) {
        NudgrRingtonePlayer.stop()
        val manager = reactApplicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.activeNotifications.filter { it.tag?.startsWith("nudgr_") == true }.forEach { manager.cancel(it.tag, it.id) }
        NudgrIncomingState.clear(reactApplicationContext)
        NudgrNativeBridge.clearInitialAction(reactApplicationContext)
        bgExecutor.execute {
            NudgrGeofenceManager.stopAndClearForOwner(reactApplicationContext, null, "account_clear")
        }
        setLockscreenAllowed(false, promise)
    }

    override fun invalidate() {
        NudgrRingtonePlayer.stop()
        super.invalidate()
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required for React Native NativeEventEmitter
    }

    @ReactMethod
    fun removeListeners(count: Int) {
        // Required for React Native NativeEventEmitter
    }
}
