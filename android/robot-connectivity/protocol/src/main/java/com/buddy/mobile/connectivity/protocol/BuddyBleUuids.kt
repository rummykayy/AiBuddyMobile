package com.buddy.mobile.connectivity.protocol

import java.util.UUID

/**
 * Central BLE GATT UUID registry for Buddy ESP32-S3 Mini communication.
 * All BLE modules MUST reference these constants; never duplicate UUID literals elsewhere.
 *
 * NOTE: Subject to hardware contract confirmation against the target ESP32-S3 Mini firmware
 * (see firmware-integration/protocol-specification/INTEGRATION_CONTRACT.md).
 */
object BuddyBleUuids {
    val SERVICE_BUDDY: UUID = UUID.fromString("b0dd1000-7a3e-4c19-9b4a-1e8f2c000000")

    val CHAR_DEVICE_INFO: UUID = UUID.fromString("b0dd1001-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_PAIRING_CHALLENGE: UUID = UUID.fromString("b0dd1002-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_SESSION_CONTROL: UUID = UUID.fromString("b0dd1003-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_ROBOT_STATUS: UUID = UUID.fromString("b0dd1004-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_COMMAND: UUID = UUID.fromString("b0dd1005-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_EVENT: UUID = UUID.fromString("b0dd1006-7a3e-4c19-9b4a-1e8f2c000000")
    val CHAR_WIFI_PROVISION: UUID = UUID.fromString("b0dd1007-7a3e-4c19-9b4a-1e8f2c000000")

    val CCCD_DESCRIPTOR: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}
