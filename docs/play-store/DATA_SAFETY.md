# Google Play Data Safety Declaration — Buddy Mobile AI

This document maps the actual behavior of `com.buddy.mobile.ai` to Google Play Console's **Data Safety** form.

## 1. Summary Answers
- **Does your app collect or share any of the required user data types?** **Yes** (only if the user opts into Buddy Cloud account sign-in, cloud memory sync, or cloud Gemini Live sessions; offline local-only mode sends zero user data to Buddy Cloud).
- **Is all of the user data collected by your app encrypted in transit?** **Yes** (`https://` and `wss://` enforced in release builds; `android:usesCleartextTraffic` is disabled in release).
- **Do you provide a way for users to request that their data is deleted?** **Yes** (in-app per-memory deletion, per-robot context clearing, and full account deletion via `DELETE /api/v1/auth/account`).

## 2. Data Types Collected (Optional Cloud Sync / Account Mode)

| Category | Data Type | Collected | Shared with Third Parties | Purpose | Ephemeral / User Control |
|---|---|---|---|---|---|
| Personal info | Email address, Display name | Yes (only on account registration/login) | No | Account management, authentication | Optional; deletable via in-app Account Deletion |
| App activity / User content | Text conversation summaries & approved memories | Yes (only when cloud sync is enabled) | No | Cross-device memory sync (`account_id` + `robot_id` isolated) | Optional; user can inspect & delete any record |
| Audio | Voice / sound recordings | **Conditional** (only if user explicitly initiates a Gemini Live cloud voice session; **off by default**) | Processed via authorized Google Gemini Live session only when explicitly triggered | Cloud AI voice interaction | Processed ephemerally; never persisted as raw audio memory |
| App info & performance | Usage quota counters (request count, seconds) | Yes (for subscribed/cloud users) | No | Quota metering & billing | Tied to account |
| Device or other IDs | Paired `robot_id` & app-scoped `device_id` | Yes (when cloud-registered) | No | Multi-robot device registry (max 5 robots) | User-controlled; unpair/delete anytime |

## 3. Permissions Justification (Play Console)
- `RECORD_AUDIO`: Explicit phone-mic voice input during active `BuddyRobotSessionService` sessions when the user selects `PHONE_MIC`.
- `BLUETOOTH_SCAN` (`neverForLocation`) & `BLUETOOTH_CONNECT`: BLE discovery, challenge-response pairing, and encrypted Wi-Fi provisioning of ESP32-S3-N16R8 Buddy robots.
- `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`): Required by Android 10–11 OS for BLE scanning only; never used to track or transmit user location.
- `FOREGROUND_SERVICE_CONNECTED_DEVICE` & `FOREGROUND_SERVICE_MICROPHONE`: User-visible, stoppable notification (`BuddyRobotSessionService`) active only during user-initiated robot sessions.
- `POST_NOTIFICATIONS`: Displays the persistent stoppable foreground session notification on Android 13+.
