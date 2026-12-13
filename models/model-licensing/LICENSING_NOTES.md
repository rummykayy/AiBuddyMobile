# Model Licensing & Distribution Notes — Buddy Mobile AI

## 1. Mandatory Commercial Clearance Gate
- **No model weight files (`.gguf`) are bundled inside the APK or committed to Git.**
- Before publishing any model entry to the production Buddy Cloud catalogue (`/api/v1/models/catalogue`), legal/licensing clearance MUST be verified and recorded via `license_id` and `commercial_allowed`.
- `ModelSelector` and `ModelManifestVerifier` enforce `commercial_allowed == true` by default in production.

## 2. Model Family Licensing Matrix (Verify Per Checkpoint Release)
| Artifact | Upstream License | Commercial Status | Notes |
|---|---|---|---|
| `Qwen2.5-0.5B-Instruct` (GGUF Q4_K_M) | Apache-2.0 | Allowed (`commercial_allowed: true`) | Must retain `LICENSE` and `NOTICE` attributions in app About/Open Source Licenses screen. |
| `Qwen2.5-1.5B-Instruct` (GGUF Q4_K_M) | Apache-2.0 | Allowed (`commercial_allowed: true`) | Must retain `LICENSE` and `NOTICE` attributions. |
| `Qwen2.5-3B-Instruct` (GGUF Q4_K_M) | Qwen Research License (check specific checkpoint!) | **Hold (`commercial_allowed: false`) until commercial checkpoint / license verified** | Certain Qwen2.5-3B weights carry the Qwen Research License rather than Apache-2.0. Do not flip `commercial_allowed` to `true` without verified commercial license terms or switching to an Apache-2.0 licensed model. |
| `llama.cpp` (`b9999` vendored) | MIT License | Allowed | Retain `llama.cpp` MIT license text in APK notices. |

## 3. Signing & Integrity Requirements
- Every downloadable GGUF manifest MUST carry:
  1. Exact byte length (`file_size_bytes`).
  2. Lowercase SHA-256 hex digest (`sha256`).
  3. Cryptographic signature (`Ed25519` or `SHA256withECDSA`) over `model_id|version|file_name|file_size_bytes|sha256|license_id|commercial_allowed`.
  4. Valid `GGUF` magic header (`0x47 0x47 0x55 0x46`, version 1–3) verified on-device before loading into `llama.cpp`.
- Private signing keys MUST live exclusively in Buddy Cloud CI/HSM secrets, never in the Android repository or APK.
