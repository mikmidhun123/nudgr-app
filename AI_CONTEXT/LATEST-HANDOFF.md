# Nudgr — Latest Agent Handoff

**2026-12-03, Asia/Kolkata: Upgraded Android incoming alerts (`nudgr_calls_v5`) to ring with the recipient's configured Android phone ringtone in both background/lockscreen notifications and foreground call UI (iOS held). `npm run check` (66/66 tests), Kotlin `:app:testReleaseUnitTest`, `:app:lintVitalRelease`, `:app:assembleRelease`, and 46/46 16 KB alignment checks pass; fresh `nudgr-device-test.apk` ready.**

## Summary of 2026-12-03 Changes

- **Native Foreground System Ringtone Player (`NudgrRingtonePlayer.kt`):**
  - Plays `RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)` (`Settings.System.DEFAULT_RINGTONE_URI`) on `AudioAttributes.USAGE_NOTIFICATION_RINGTONE`.
  - Respects `AudioManager.RINGER_MODE_SILENT` / `RINGER_MODE_VIBRATE` and explicit `"None"` system ringtone selection (keeps vibration without bypassing silent mode via media stream).
  - Loops via `Ringtone.isLooping = true` on API 28+ with a 400ms `Handler` restart loop on API 24–27, and automatically falls back to `R.raw.ringtone` if an OEM blocks third-party access to a custom ringtone URI.
- **Native Call Channel Upgrade (`NudgrNotificationHelper.kt`):**
  - Bumped `CHANNEL_ID` from `nudgr_calls_v4` to `nudgr_calls_v5` and deleted `nudgr_calls_v4` cleanly so Android applies the system phone ringtone URI (`DEFAULT_RINGTONE_URI`) instead of the old immutable channel sound.
  - Preserved `CATEGORY_CALL`, `PRIORITY_MAX`, `FLAG_INSISTENT` 30s loop, conditional `setFullScreenIntent` (`canUseFullScreenIntent()`), and Answer/Decline actions, plus `R.raw.ringtone` compile-time reference for `shrinkResources true`.
- **Lifecycle, Hardware Volume Silence & Readiness Diagnostics (`MainActivity.kt`, `NudgrNotificationActionReceiver.kt`, `NudgrNativeModule.kt`, `NudgrReceiverWorkers.kt`, `PermissionNotice.js`, `ProfileScreen.js`):**
  - Pressing hardware Volume Down / Volume Up / Mute while `NudgrRingtonePlayer.isPlaying()` silences the foreground ringtone immediately without declining (`MainActivity.onKeyDown`).
  - Stopped `NudgrRingtonePlayer` on Answer/Decline/Dismiss actions, 31s `MISSED` timeout, account clear, and React module `invalidate()` (intentionally NOT inside `cancelNotification` so `IncomingNudge.js` dismissing the native notification after starting foreground audio does not kill foreground ringing).
  - Extended `getSystemReadiness()` with `callsChannelSilent`, `callsChannelLowImportance`, `callsChannelSoundUri`, and `systemRingtoneTitle`, surfaced in `PermissionNotice.js` and `ProfileScreen.js` diagnostics.
- **JS Ringtone & Channel Sync (`src/notifications/ringtone.js`, `nativeNotificationBridge.js`, `localNotifications.js`):**
  - `ringtone.js` prefers `NativeModules.NudgrNativeModule.startSystemRingtone()` on Android and falls back to `expo-audio` `ringtone.mp3` when native playback fails/is unavailable, keeping Node `vm` test isolation intact.
  - Synced `NATIVE_CALLS_CHANNEL_ID` and `NUDGR_CALLS_CHANNEL_ID` to `'nudgr_calls_v5'`.
- **Tests, Build & Verification:**
  - Updated `tests/fcm-regression.test.cjs` for `nudgr_calls_v5` and added coverage for native system ringtone start/stop, fallback, and in-flight cancellation; added `incomingCallChannelMigratesFromV4ToV5` to `NudgrIncomingPolicyTest.kt`.
  - `npm.cmd run check`: **66/66 unit tests PASS**, ESLint 0 errors, TypeScript 0 errors.
  - `:app:testReleaseUnitTest`, `:app:lintVitalRelease`, `:app:assembleRelease`: **BUILD SUCCESSFUL**.
  - `tools/verify-android-artifact.py`: **46/46 64-bit `.so` libraries PASS** 16 KB alignment (`elfAndApkZipAlignmentPassed: true`).
    - `app-release-unsigned.apk`: SHA256 `41f137f844d6a7650b3ab4c8ff8bb2bfb67db1cb088ad744f4d9529e75274e72` (85,600,655 bytes).
    - `nudgr-device-test.apk`: SHA256 `d50fe753e77ffd867714a171675e97fe5ccbba7a527f54cae652bd9e95bc1fe3` (85,717,034 bytes).
  - Note: `graphify` CLI remains blocked by Windows Application Control policy on this machine; no Firebase deployment or Git commit/push performed.

---

# Nudgr — Prior Handoff (2026-12-01)

**2026-12-01, Asia/Kolkata: Read-only live `nudgr-e6049` forensic diagnosis after IRL test uncovered exact failure chain (zero `triggerEvents` written today; live `5emSq5brHrm9SAfaiULB` deadlocked in legacy `status: "triggered"`, `NudgrGeofenceReceiver` `exported="false"`, `WorkManager`-only Doze deferral, and missing `AppState` permission-resume re-sync). All 4 code/rules defects fixed, tested (`65/65` JS/TS + Kotlin release JUnit), and rebuilt into `nudgr-device-test.apk`.**

- Live `nudgr-e6049` `firestore:rules` and all 8 `functions` were deployed live on `2026-12-01T10:17Z` (user-authorized).
- Install the updated `2026-12-03` `nudgr-device-test.apk` on both phones, enable `"Allow full-screen alerts"` and unmute `nudgr_calls_v5` if prompted in `PermissionNotice`, and Lock 🔒 Nudgr in Recents on iQOO Neo 9 Pro before the physical two-phone test.
