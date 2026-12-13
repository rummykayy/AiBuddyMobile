# Buddy BLE GATT Protocol Specification (Draft Contract v1)

## Central UUID Registry
Defined solely in `android/robot-connectivity/protocol/.../BuddyBleUuids.kt`:
- **Service UUID:** `b0dd1000-7a3e-4c19-9b4a-1e8f2c000000`
- `DEVICE_INFO` (`b0dd1001-...`): Read — Robot ID, hardware revision, firmware version, capabilities.
- `PAIRING_CHALLENGE` (`b0dd1002-...`): Write/Notify — Authenticated challenge-response pairing bootstrap.
- `SESSION_CONTROL` (`b0dd1003-...`): Write/Notify — Start/resume/terminate phone-host session.
- `ROBOT_STATUS` (`b0dd1004-...`): Read/Notify — Battery %, Wi-Fi state, active AI mode, safety flags.
- `COMMAND` (`b0dd1005-...`): WriteWithResponse — Allowlisted control & emergency stop commands with sequence number.
- `EVENT` (`b0dd1006-...`): Notify — Hardware events, sensor alerts, ACKs.
- `WIFI_PROVISION` (`b0dd1007-...`): WriteWithResponse — Encrypted Wi-Fi SSID/PSK + session endpoint bootstrap.

## Constraints
- **No continuous audio over BLE.** Audio uses Wi-Fi WebSocket binary frames.
- Sequence numbers, ACKs, timeouts, and duplicate suppression are mandatory on `COMMAND` and `SESSION_CONTROL`.
