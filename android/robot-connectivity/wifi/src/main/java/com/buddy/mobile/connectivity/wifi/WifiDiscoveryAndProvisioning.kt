package com.buddy.mobile.connectivity.wifi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.buddy.mobile.connectivity.ble.BleSessionCrypto
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class WifiProvisionConfig(
    @SerialName("ssid") val ssid: String,
    @SerialName("psk") val psk: String,
    @SerialName("ws_port") val wsPort: Int = 8765,
    @SerialName("use_tls") val useTls: Boolean = true
) {
    init {
        require(ssid.isNotBlank()) { "Wi-Fi SSID must not be blank" }
        require(wsPort in 1..65535) { "Invalid WebSocket port: $wsPort" }
    }
}

data class DiscoveredWifiRobot(
    val serviceName: String,
    val hostAddress: String,
    val port: Int
)

/**
 * Coordinates encrypted Wi-Fi provisioning payload creation for BLE `WIFI_PROVISION`.
 */
class WifiProvisioningCoordinator @Inject constructor() {
    private val json = Json { encodeDefaults = true }

    fun buildEncryptedProvisionPayload(
        config: WifiProvisionConfig,
        bleSessionKey32: ByteArray
    ): ByteArray {
        val raw = json.encodeToString(config).toByteArray(Charsets.UTF_8)
        return BleSessionCrypto.encryptProvisioningPayload(bleSessionKey32, raw)
    }
}

/**
 * mDNS discovery for Buddy robots on the local Wi-Fi network.
 * Discovery ONLY — never trusted as authentication.
 */
@Singleton
class WifiDiscoveryManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    fun discoverRobots(serviceType: String = BUDDY_MDNS_TYPE): Flow<DiscoveredWifiRobot> = callbackFlow {
        val manager = nsdManager
        if (manager == null) {
            close(IllegalStateException("NsdManager unavailable"))
            return@callbackFlow
        }
        val executor = Executors.newSingleThreadExecutor()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    manager.registerServiceInfoCallback(
                        serviceInfo,
                        executor,
                        object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                            override fun onServiceUpdated(updated: NsdServiceInfo) {
                                val host = updated.hostAddresses.firstOrNull()?.hostAddress ?: return
                                trySend(DiscoveredWifiRobot(updated.serviceName, host, updated.port))
                                runCatching { manager.unregisterServiceInfoCallback(this) }
                            }
                            override fun onServiceLost() = Unit
                            override fun onServiceInfoCallbackUnregistered() = Unit
                        }
                    )
                } else {
                    @Suppress("DEPRECATION")
                    manager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = info.host?.hostAddress ?: return
                                trySend(DiscoveredWifiRobot(info.serviceName, host, info.port))
                            }
                        }
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close(IllegalStateException("mDNS discovery start failed: $errorCode"))
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose {
            runCatching { manager.stopServiceDiscovery(listener) }
            executor.shutdown()
        }
    }

    companion object {
        const val BUDDY_MDNS_TYPE = "_buddy-robot._tcp."
    }
}
