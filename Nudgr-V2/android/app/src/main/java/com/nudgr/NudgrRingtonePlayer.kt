package com.nudgr

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Plays the recipient's configured Android phone ringtone natively on USAGE_NOTIFICATION_RINGTONE
 * when Nudgr is in the foreground, falling back to the bundled raw ringtone if an OEM blocks
 * third-party access to a custom ringtone URI.
 */
object NudgrRingtonePlayer {
    private const val TAG = "NudgrRingtonePlayer"
    private var activeRingtone: Ringtone? = null
    private var active = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var loopRunnable: Runnable? = null

    private fun ringtoneAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .build()
    }

    @Synchronized
    fun isPlaying(): Boolean = active

    @Synchronized
    fun start(context: Context): Boolean {
        stop()
        val appCtx = context.applicationContext

        val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = audioManager?.ringerMode
        if (ringerMode == AudioManager.RINGER_MODE_SILENT || ringerMode == AudioManager.RINGER_MODE_VIBRATE) {
            active = false
            return true
        }

        val actualNone = try {
            RingtoneManager.getActualDefaultRingtoneUri(appCtx, RingtoneManager.TYPE_RINGTONE) == null
        } catch (_: Exception) {
            false
        }
        if (actualNone) {
            active = false
            return true
        }

        val primaryUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: Settings.System.DEFAULT_RINGTONE_URI

        var ringtone: Ringtone? = null
        try {
            val candidate = RingtoneManager.getRingtone(appCtx, primaryUri)
            if (candidate != null) {
                candidate.audioAttributes = ringtoneAudioAttributes()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    candidate.isLooping = true
                }
                candidate.play()
                ringtone = candidate
            }
        } catch (e: Exception) {
            Log.w(TAG, "Primary system ringtone failed (${e.javaClass.simpleName}), trying bundled fallback")
            try {
                ringtone?.stop()
            } catch (_: Exception) {}
            ringtone = null
        }

        if (ringtone == null) {
            try {
                val fallbackUri = NudgrNotificationHelper.fallbackRingtoneUri(appCtx)
                val fallback = RingtoneManager.getRingtone(appCtx, fallbackUri)
                if (fallback != null) {
                    fallback.audioAttributes = ringtoneAudioAttributes()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        fallback.isLooping = true
                    }
                    fallback.play()
                    ringtone = fallback
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fallback ringtone failed (${e.javaClass.simpleName})")
                stop()
                return false
            }
        }

        if (ringtone == null) {
            stop()
            return false
        }

        activeRingtone = ringtone
        active = true

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            val runnable = object : Runnable {
                override fun run() {
                    synchronized(this@NudgrRingtonePlayer) {
                        val current = activeRingtone
                        if (active && current != null) {
                            if (!current.isPlaying) {
                                try {
                                    current.play()
                                } catch (_: Exception) {}
                            }
                            mainHandler.postDelayed(this, 400L)
                        }
                    }
                }
            }
            loopRunnable = runnable
            mainHandler.postDelayed(runnable, 400L)
        }

        return true
    }

    @Synchronized
    fun stop() {
        active = false
        loopRunnable?.let { mainHandler.removeCallbacks(it) }
        loopRunnable = null
        try {
            activeRingtone?.stop()
        } catch (_: Exception) {}
        activeRingtone = null
    }
}
