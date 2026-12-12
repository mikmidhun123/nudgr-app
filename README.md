# Nudgr

**Smart arrival-triggered voice & call-style reminders for Android.**

Nudgr lets paired users send location-triggered reminders ("Nudgrs") that automatically ring the recipient like an incoming phone call when the sender enters a configured geofence radius around a destination.

---

## Project Purpose & Problem Solved

Standard location reminders only notify *your own* phone when you arrive somewhere, and casual chat messages are easy to miss while commuting or driving.

Nudgr solves this for family, friends, and travel companions by shifting geofence monitoring to the **sender's device** and delivering a **high-priority, call-style incoming alert** on the **recipient's device**—complete with custom recorded voice notes or text-to-speech playback—without requiring the recipient to share or grant background location permissions.

---

## Main Features

- **Sender-Owned Geofencing:** Only the sender's device monitors GPS/geofences; the recipient's device requires zero location permissions.
- **Call-Style Incoming Alerts (`nudgr_calls_v5`):** High-priority data-only FCM wakes the recipient's device with a looping system phone ringtone, lock-screen/heads-up notification, `Answer` and `Decline` actions, hardware volume-key silence, and a 31-second missed-call timeout.
- **Voice Notes & TTS Fallback:** Senders can record voice notes (stored privately in Cloudflare R2 via a Firebase-authenticated Cloudflare Worker) or send text messages spoken via `expo-speech`.
- **Interactive Map Pinning:** Embedded OpenStreetMap + Leaflet picker (`LocationPickerModal`) or current GPS capture, with adjustable geofence radius (`2.5 km` – `10.0 km`).
- **Flexible Repeat & Schedule Policies:** Supports `Once`, `Once per day`, and `Multiple per day` (with 200 m exit hysteresis and configurable cooldown from `5` to `720` minutes), plus weekday and time-window schedules.
- **Verified Peer Connections:** Mutual pairing using 8-character invitation codes verified by Cloud Functions and enforced in `firestore.rules`.
- **Swipe-to-Delete / Hide:** Asymmetric swipe gestures on `My Nudgrs` (senders permanently delete the Firestore document and R2 voice object; recipients hide received reminders).
- **Offline Outbox & Recovery:** Native `WorkManager` retry queue (`NetworkType.CONNECTED`) and reboot/package-update/permission-resume geofence re-registration.

---

## Screenshots

> Captured directly from the running `Nudgr v1.0.1` Android build on an Android emulator using a synthetic test account.

| Login / Sign Up | Home Dashboard | Connections |
| :---: | :---: | :---: |
| <img src="docs/screenshots/01-login-signup.png" width="240" alt="Login and Sign Up" /> | <img src="docs/screenshots/02-home.png" width="240" alt="Home Dashboard" /> | <img src="docs/screenshots/03-connections.png" width="240" alt="Connections" /> |

| Create a Nudgr | My Nudgrs | Incoming Nudgr Alert | Profile & Diagnostics |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/04-create-nudgr.png" width="200" alt="Create a Nudgr" /> | <img src="docs/screenshots/05-my-nudgrs.png" width="200" alt="My Nudgrs" /> | <img src="docs/screenshots/06-incoming-notification.png" width="200" alt="Incoming Nudgr Notification" /> | <img src="docs/screenshots/07-profile-readiness.png" width="200" alt="Profile and System Readiness" /> |

---

## Technology Stack

| Layer | Technology |
| :--- | :--- |
| **Mobile Framework** | React Native `0.86.3`, Expo `57.0.31`, React `19.2.3`, Hermes |
| **Language** | JavaScript, TypeScript `6.0.3`, Kotlin `2.3.20` (Android Native) |
| **UI & Animations** | `react-native-reanimated` `4.5.1`, `react-native-gesture-handler`, `react-native-webview` (Leaflet/OSM), `expo-haptics` |
| **Location & Geofencing** | Android `GeofencingClient` (Play Services), `WorkManager`, `expo-location` |
| **Audio & Speech** | `NudgrRingtonePlayer.kt` (`AudioAttributes.USAGE_NOTIFICATION_RINGTONE`), `expo-audio`, `expo-speech` |
| **Backend & Database** | Firebase Auth, Cloud Firestore, Firebase Cloud Messaging (FCM), Firebase Cloud Functions (Node.js) |
| **Voice Media Storage** | Cloudflare Workers + Cloudflare R2 (`worker/index.js`) |
| **Android Build** | Gradle `9.3.1`, minSdk `24`, targetSdk `36` (Android 16), NDK `27.1.12297006`, 16 KB page-aligned native `.so` |

---

## Application Architecture

```text
+-------------------------------------------------------------------+
|                        Sender Device (Phone A)                    |
|  React Native UI  -->  triggerEngine.js  -->  NudgrGeofenceManager|
|                                                |                  |
|                                  GeofencingClient + Outer Ring    |
|                                                |                  |
|                                  NudgrGeofenceReceiver (goAsync)  |
|                                                |                  |
|                                  Atomic Firestore Transaction     |
+------------------------------------------------|------------------+
                                                 |
                                                 v
+-------------------------------------------------------------------+
|                         Firebase Backend                          |
|  Cloud Firestore (nudges/{id}/triggerEvents/{eventId})            |
|        |                                                          |
|        +--> Cloud Function: sendNudgeOnTrigger / retryPending     |
|        |                                                          |
|        +--> High-Priority Data-Only FCM                           |
+------------------------------------------------|------------------+
                                                 |
                                                 v
+-------------------------------------------------------------------+
|                       Recipient Device (Phone B)                  |
|  NudgrFirebaseMessagingService  -->  NudgrNotificationHelper      |
|        |                                    |                     |
|        |                        nudgr_calls_v5 (Answer / Decline) |
|        v                                    |                     |
|  NudgrRingtonePlayer  <---------------------+                     |
|        |                                                          |
|        +--> IncomingNudge.js (Play R2 Voice Note or TTS)          |
+-------------------------------------------------------------------+
```

---

## Sender & Recipient Workflow

### 1. Pairing (`MyConnectionScreen`)
- Each user receives an 8-character invitation code.
- Entering a peer's code calls the `connectByCode` Cloud Function, which creates a verified bidirectional document in `connections/{uidA_uidB}`.

### 2. Creating a Nudgr (`CreateNudgeScreen`)
- The sender selects a connected peer, writes a message (and optionally records a voice note uploaded to Cloudflare R2), pins a destination on the map or via GPS, chooses a trigger radius (`2.5 km` – `10.0 km`), and configures repeat/schedule rules.

### 3. Triggering & Alerting
- **Sender (`Phone A`):** Native Kotlin geofences monitor entry into the target zone. On arrival, `NudgrGeofenceReceiver` validates eligibility via `NudgrTriggerPolicy.kt` and commits an atomic `triggerEvents` document (with `WorkManager` retry if offline).
- **Recipient (`Phone B`):** `sendNudgeOnTrigger` dispatches a high-priority data-only FCM payload. `NudgrFirebaseMessagingService` posts a call-style notification on channel `nudgr_calls_v5` and starts ringing. Answering opens `IncomingNudge.js` to stream the R2 voice note or speak the message via TTS.

---

## Geofencing & Notification Delivery

- **Concentric Approach Ring:** Alongside the primary geofence of radius $R$, `NudgrGeofenceManager.kt` registers an outer wake-up ring at $\min(R + 3000\text{ m}, 15000\text{ m})$ to wake the device earlier on approach.
- **Fast `goAsync()` Evaluation:** `NudgrGeofenceReceiver` holds a short `PARTIAL_WAKE_LOCK` inside `goAsync()` to evaluate schedule/cooldown/exit-hysteresis rules and commit the Firestore trigger transaction without waiting for deferred `JobScheduler` windows.
- **Deterministic Shared Policy:** `NudgrTriggerPolicy.kt` and `src/location/geoUtils.js` share deterministic golden test vectors (`tests/fixtures/trigger-policy-golden.json`) to guarantee identical repeat, schedule, and trigger-ID behavior across JS and Kotlin.
- **System Phone Ringtone (`nudgr_calls_v5`):** `NudgrRingtonePlayer.kt` plays the recipient's configured Android phone ringtone (`TYPE_RINGTONE`), respects Silent/Vibrate modes, supports hardware volume-key silencing, and falls back to the bundled `R.raw.ringtone` if an OEM restricts custom ringtone URIs.

---

## Firebase Integration Overview

- **Authentication:** Email/password auth via `@react-native-firebase/auth`.
- **Cloud Firestore:** Stores `users`, `profiles`, `connections`, `nudges`, `triggerEvents`, and `deliveryReceipts`, protected by `firestore.rules` and composite indexes in `firestore.indexes.json`.
- **Cloud Functions (`functions/`):**
  - `sendNudgeOnTrigger`: Sends FCM alerts when a `triggerEvents` document is created.
  - `retryPendingNudges`: Scheduled 1-minute retry sweep for leased/pending deliveries.
  - `expireStaleDevices`: Scheduled 24-hour cleanup for stale FCM device tokens.
  - `connectByCode`: Server-verified peer pairing via invitation code.
  - `deleteNudge`: Cascading nudge + R2 voice note deletion.
  - `getVoiceUploadUrl` / `getVoiceDownloadUrl`: Authenticated voice media URLs.
  - `syncPublicProfile`: Syncs public display fields from `users/{uid}` to `profiles/{uid}`.

---

## Installation & Development

### Prerequisites
- Node.js `22+`
- Java `21` (Temurin recommended)
- Android Studio / Android SDK (`platforms;android-36`, `build-tools;36.0.0`, `ndk;27.1.12297006`)
- Firebase project (`nudgr-e6049` or your own project)

### Setup

```bash
cd Nudgr-V2
npm install
npm install --prefix functions
```

### Verification & Tests

```bash
# Run ESLint, TypeScript check, and 66 Node unit tests
npm run check

# Run Kotlin unit tests & build QA/Release Android APKs
cd android
./gradlew :app:testReleaseUnitTest :app:lintVitalRelease :app:assembleRelease
```

### Run on Android Device / Emulator

```bash
cd Nudgr-V2
npx expo run:android
```

---

## Firebase Configuration Requirements

To run against your own Firebase project:

1. Place your Android `google-services.json` in `Nudgr-V2/` (referenced by `app.json`) and `Nudgr-V2/android/app/`.
2. Update `Nudgr-V2/.firebaserc` with your Firebase project ID.
3. Deploy Firestore rules, indexes, and Cloud Functions:
   ```bash
   firebase deploy --only firestore:rules,firestore:indexes,functions
   ```
4. *(Optional for voice notes)* Configure `Nudgr-V2/worker/wrangler.toml` (see `wrangler.toml.example`) and deploy the Cloudflare Worker with your R2 bucket binding.

> **Security Note:** Never commit `.env` files, Firebase service-account private keys, or release signing keystores (`.jks` / `.keystore`).

---

## Project Structure

```text
.
├── docs/
│   └── screenshots/              # Verified Android application screenshots
├── Nudgr-V2/
│   ├── App.js                    # Root session, navigation, & background FCM setup
│   ├── app.json                  # Expo & Android manifest configuration
│   ├── firestore.rules           # Firestore security rules
│   ├── firestore.indexes.json    # Firestore composite indexes
│   ├── android/                  # Native Android project (Kotlin geofence & call modules)
│   │   └── app/src/main/java/com/nudgr/
│   │       ├── NudgrGeofenceManager.kt
│   │       ├── NudgrGeofenceReceiver.kt
│   │       ├── NudgrGeofenceWorker.kt
│   │       ├── NudgrFirebaseMessagingService.kt
│   │       ├── NudgrNotificationHelper.kt
│   │       ├── NudgrRingtonePlayer.kt
│   │       └── NudgrTriggerPolicy.kt
│   ├── functions/                # Firebase Cloud Functions
│   ├── worker/                   # Cloudflare Worker for R2 voice storage
│   ├── src/
│   │   ├── db/                   # Firestore data access (users, connections, nudges, triggers)
│   │   ├── fcm/                  # Token sync & FCM listeners
│   │   ├── location/             # Trigger engine, outbox, & geo utilities
│   │   ├── notifications/        # Ringtone, incoming state, & native bridge
│   │   ├── runtime/              # TypeScript session, scheduling, & incoming validators
│   │   ├── ui/                   # Application screens & animated components
│   │   └── voice/                # Audio recorder, playback, R2 storage, & TTS
│   ├── tests/                    # Unit, regression, golden-policy, & integration tests
│   └── tools/                    # Build, CI, and APK 16 KB alignment verification scripts
└── LICENSE
```

---

## Current Project Status

- **Version:** `1.0.1` (`versionCode: 2`)
- **Platform:** Android (`minSdk 24`, `targetSdk 36`); iOS is currently held.
- **Verification:**
  - `npm run check`: **66/66** unit tests passing, **0** ESLint errors, **0** TypeScript errors.
  - Android Release Build: `:app:testReleaseUnitTest`, `:app:lintVitalRelease`, and `:app:assembleRelease` passing, with **46/46** 64-bit `.so` libraries verified for 16 KB page alignment.
