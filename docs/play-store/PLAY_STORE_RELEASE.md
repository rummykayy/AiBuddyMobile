# Google Play Store Release Readiness

## Requirements Status (Phase 9)
- **Android App Bundle & R8:** `.aab` build (`bundleRelease`), `isMinifyEnabled = true`, `isShrinkResources = true`, and hardened `android/app/proguard-rules.pro` configured in `android/app/build.gradle.kts`.
- **Release Signing:** Configured via `BUDDY_KEYSTORE_PATH`, `BUDDY_KEYSTORE_PASSWORD`, `BUDDY_KEY_ALIAS`, and `BUDDY_KEY_PASSWORD` (Gradle properties or environment variables; unsigned fallback if unset, zero hardcoded secrets).
- **SDK & ABI Targets:** `compileSdk = 35`, `targetSdk = 35`, `minSdk = 29` (Android 10+), `arm64-v8a`.
- **Foreground Services:** `BuddyRobotSessionService` implements a user-perceptible, stoppable notification (`connectedDevice|microphone`) with runtime `RECORD_AUDIO` permission gating and E-STOP action.
- **Security & Privacy:** Debug-only cleartext config (`src/debug/`), `android:allowBackup="false"`, zero bundled GGUF weights, zero embedded API keys, and in-app memory & account deletion.

## Play Store Submission Documents
- [Privacy Policy](./PRIVACY_POLICY.md)
- [Data Safety Declaration](./DATA_SAFETY.md)
- [Store Listing Copy](./STORE_LISTING.md)
- [Pre-Launch Release Checklist](./RELEASE_CHECKLIST.md)
