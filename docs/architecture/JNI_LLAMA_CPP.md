# JNI & llama.cpp Integration Specification

## Pinned Version Policy
- Target `llama.cpp` release tag: **`b4328`** (pinned in `android/llama-jni/CMakeLists.txt`).
- Do **not** track floating `master`/`main` branches.
- Initial ABI target: **`arm64-v8a`** (CPU inference with NEON/dot-product optimizations).
- Vulkan GPU backend: deferred for separate evaluation after CPU baseline stability is verified.
- Android NNAPI: explicitly **excluded** as a primary inference path.

## Native Interface (`com.buddy.mobile.llama.BuddyLlama`)
- `initializeModel(modelPath, contextSize, threads): Long`
- `generateResponse(handle, prompt, maxTokens): String`
- `generateStreaming(handle, prompt, maxTokens, callback): Int`
- `stopGeneration(handle)`
- `unloadModel(handle)`
- `getModelInformation(handle): String`
- `getNativeMemoryUsage(): Long`

## Threading & Memory Safety Rules
1. `BuddyLlamaManager` owns a dedicated single-thread executor (`buddy-llama-native`).
2. Main thread calls are forbidden.
3. Native handles are stored in `AtomicLong` and validated before every JNI call to prevent use-after-free.
4. Phase 1 ships the verified JNI/CMake build boundary; Phase 3 vendors `llama.cpp` into `android/llama-jni/third_party/llama.cpp` and activates real GGUF loading.
