# Android Build & Toolchain Setup

## Required Local Toolchain (Phase 1+)

To compile the multi-module Kotlin + Jetpack Compose + NDK (`arm64-v8a`) project:

1. **JDK 17** (e.g., Eclipse Temurin 17 or Android Studio bundled JBR 17).
2. **Android Studio** (Ladybug or newer) or **Android SDK Command-line Tools**:
   - Android SDK Platform **API 35** (`platforms;android-35`)
   - Android SDK Build-Tools **35.0.0**
   - Android NDK **27.x** (`ndk;27.0.12077973` or compatible)
   - CMake **3.22.1** (`cmake;3.22.1`)
3. **Gradle 8.9** (configured via `android/gradle/wrapper/gradle-wrapper.properties`, AGP `8.7.3`, Kotlin `2.0.21`).

## Initial Setup Steps

1. Copy `android/local.properties.example` to `android/local.properties` and set `sdk.dir` to your Android SDK location.
2. Set `JAVA_HOME` to a JDK 17 installation.
3. Verify ABI target is `arm64-v8a` in `android/app/build.gradle.kts` and `android/llama-jni/build.gradle.kts`.
4. Build debug APK:
   ```powershell
   cd Buddy-Mobile-AI\android
   .\gradlew assembleDebug
   ```
5. Run unit tests:
   ```powershell
   .\gradlew testDebugUnitTest
   ```
