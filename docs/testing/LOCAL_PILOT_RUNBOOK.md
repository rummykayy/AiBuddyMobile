# Local Physical Device Pilot & Benchmark Runbook

## Scope & Verification Separation
- **Automated unit & mock-robot tests** validate Kotlin logic, JNI wrappers, concurrency limits, and protocol framing against simulated targets.
- **Physical device qualification** MUST be run on real `arm64-v8a` Android phones (4 GB, 6–8 GB, and 12 GB+ RAM tiers) before marking any `(device, model)` pair as `QUALIFIED` in `DeviceQualificationRegistry`. Untested combinations are strictly rejected (`QualificationStatus.UNTESTED`).

## Prerequisites
1. Windows host with Android SDK Platform-Tools (`%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`).
2. Physical Android phone (Android 10 / API 29+, `arm64-v8a`, Developer Options & USB Debugging enabled).
3. Built debug APK:
   `d:\Project\AIBuddyRobot_Mobile\Buddy-Mobile-AI\android\app\build\outputs\apk\debug\app-debug.apk`
4. A commercially cleared Qwen2.5 GGUF model file (for example `qwen2.5-0.5b-instruct-q4_k_m.gguf` or `qwen2.5-1.5b-instruct-q4_k_m.gguf`, Apache-2.0) and its signed manifest metadata.
xxxxxxxxxxx
## 1. Verify Device Attachment & ABI
```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb shell getprop ro.product.manufacturer
& $adb shell getprop ro.product.model
& $adb shell getprop ro.product.cpu.abi
& $adb shell cat /proc/meminfo | Select-String "MemTotal|MemAvailable"
```
Confirm `ro.product.cpu.abi` reports `arm64-v8a` and the device appears as `device` (not `unauthorized` or `offline`).

## 2. Sideload the Debug APK
```powershell
& $adb install -r -d "d:\Project\AIBuddyRobot_Mobile\Buddy-Mobile-AI\android\app\build\outputs\apk\debug\app-debug.apk"
```
Verify package installation (debug build uses `.debug` suffix):
```powershell
& $adb shell pm list packages com.buddy.mobile.ai
```

## 3. Push a Qwen2.5 GGUF Model for Local Pilot Testing
Push the GGUF file into app-accessible external files directory (no root required for `com.buddy.mobile.ai.debug`):
```powershell
$modelLocal = "D:\path\to\qwen2.5-0.5b-instruct-q4_k_m.gguf"
$modelRemoteDir = "/sdcard/Android/data/com.buddy.mobile.ai.debug/files/models"

& $adb shell mkdir -p $modelRemoteDir
& $adb push $modelLocal "$modelRemoteDir/qwen2.5-0.5b-instruct-q4_k_m.gguf"
```
Verify SHA-256 and GGUF magic bytes (`47 47 55 46` = `GGUF`) on-device:
```powershell
& $adb shell sha256sum "$modelRemoteDir/qwen2.5-0.5b-instruct-q4_k_m.gguf"
& $adb shell head -c 4 "$modelRemoteDir/qwen2.5-0.5b-instruct-q4_k_m.gguf"
```

## 4. Launch App & Capture JNI / Benchmark Telemetry
Start the app and stream `BuddyLlamaJNI` + runtime logs:
```powershell
& $adb logcat -c
& $adb shell am start -n com.buddy.mobile.ai.debug/com.buddy.mobile.ai.MainActivity
& $adb logcat -s BuddyLlamaJNI:I AndroidRuntime:E
```
While running a pilot benchmark on the phone:
- Confirm `Loading ggml backends from: ...` appears once in `BuddyLlamaJNI` logs.
- Monitor memory & thermal state from the host during inference:
```powershell
& $adb shell dumpsys meminfo com.buddy.mobile.ai.debug | Select-String "TOTAL|Native Heap"
& $adb shell dumpsys thermalservice | Select-String "Current Status"
& $adb shell dumpsys battery | Select-String "level|temperature"
```

## 5. Qualification Acceptance Gates (from `models/benchmark-profiles/device-profiles.json`)
A `(device, model)` pair may only be marked `QUALIFIED` when ALL gates pass on the target physical device:
- **Throughput:** `>= 8.0 tok/s` (`>= 10.0 tok/s` for 8 GB tier 3B upgrade).
- **TTFT:** `<= 1800 ms` (4 GB), `<= 2000 ms` (6 GB), `<= 2200 ms` (8 GB), `<= 2500 ms` (12 GB+).
- **Model Load Time:** `<= 10000 ms`.
- **Peak Native RSS:** within tier budget (`1100 MB` / `1750 MB` / `2500 MB` / `3400 MB`).
- **Thermal & Battery:** end thermal `<= MODERATE`, battery drop `<= 5%` during benchmark run.
- **Reconnect Latency:** BLE `<= 3000 ms`, Wi-Fi WebSocket `<= 2000 ms`.
- **Multi-Robot Isolation:** up to 5 paired robots with `max_active_local_generations == 1` and zero cross-robot context leakage.
