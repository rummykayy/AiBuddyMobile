# Google Play Release Checklist — Buddy Mobile AI

## 1. Build, Signing & Binary Verification
- [x] `compileSdk = 35`, `targetSdk = 35`, `minSdk = 29`, `abiFilters += "arm64-v8a"` configured in `android/app/build.gradle.kts`
- [x] R8 code shrinking (`isMinifyEnabled = true`) and resource shrinking (`isShrinkResources = true`) enabled for `release`
- [x] Hardened `android/app/proguard-rules.pro` covering `com.buddy.mobile.llama.**`, Hilt, Room, Kotlinx Serialization, OkHttp/Okio, Security Crypto / Tink, and Coroutines
- [x] Release `signingConfig` reads `BUDDY_KEYSTORE_PATH`, `BUDDY_KEYSTORE_PASSWORD`, `BUDDY_KEY_ALIAS`, `BUDDY_KEY_PASSWORD` from Gradle properties / environment variables (zero hardcoded secrets)
- [ ] Generate upload keystore outside Git and upload `.aab` with Google Play App Signing enabled
- [ ] Verify release `.aab` (`.\gradlew.bat bundleRelease`) installs and runs cleanly via `bundletool` on physical `arm64-v8a` Android devices

## 2. Manifest, Permissions & Foreground Services
- [x] `BuddyRobotSessionService` declared in `AndroidManifest.xml` with `android:foregroundServiceType="connectedDevice|microphone"` and `android:exported="false"`
- [x] User-perceptible persistent notification with **Stop Session** and **E-STOP** actions (`BuddyRobotSessionService`)
- [x] Runtime permission gating before requesting `FOREGROUND_SERVICE_TYPE_MICROPHONE`
- [x] `android:allowBackup="false"` and release TLS enforcement (`network_security_config.xml` is `src/debug/` only)

## 3. Privacy, Policy & Play Console Forms
- [x] Privacy Policy authored (`PRIVACY_POLICY.md`) — host at public HTTPS URL before Play submission
- [x] Data Safety declaration mapped (`DATA_SAFETY.md`)
- [x] Store listing copy prepared (`STORE_LISTING.md`)
- [x] In-app memory deletion and account deletion (`DELETE /api/v1/auth/account`) implemented
- [ ] Record short Play Console review video demonstrating BLE pairing, `BuddyRobotSessionService` foreground notification + Stop button, and permission prompts
- [ ] Complete Internal Testing -> Closed Testing (12+ testers / 14 days if required for personal Play accounts) -> Production rollout
