package io.github.lswlc33.zeehocoui.platform

import androidx.compose.runtime.staticCompositionLocalOf
import io.github.lswlc33.zeehocoui.data.AppFeatureIdentity
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/** Platform work starts only from an explicit command. Opening a session never requests permission. */
public interface DeviceHostPort {
    public fun open(identity: AppFeatureIdentity, route: String): DeviceHostSession

    /** Called after real home data has rendered. The host owns this read-only feed across pages.
     * Only an already remembered device may reconnect silently. Unsupported hosts do nothing. */
    public fun homeExternal(identity: AppFeatureIdentity): StateFlow<DeviceExternalSnapshot>? = null
}

public interface DeviceHostSession {
    public val state: StateFlow<DeviceHostSnapshot>
    public val defaultFlashPort: Int get() = 10086
    public val supportsBluetoothOta: Boolean get() = false
    public suspend fun pickMeterAppFile(key: Boolean): ByteArray? = null
    /** Called on a worker thread. Validate the captured route before each write. */
    public fun openMeterApps(revision: String): MeterAppConnection = error("HOST_REQUIRED")
    public suspend fun perform(command: DeviceHostCommand): DeviceHostResult
    public suspend fun loadFirmware(file: FirmwareFile, localOnly: Boolean = false): Boolean = false
    /** Immediately revoke callbacks and queued writes, then release the platform transport. */
    public fun close()
}

public val LocalDeviceHostPort = staticCompositionLocalOf<DeviceHostPort?> { null }
public val LocalDeviceHostSession = staticCompositionLocalOf<DeviceHostSession?> { null }

public enum class DeviceHostAction {
    ControllerConnect, ControllerSelect, ControllerWrite,
    ExternalScan, ExternalStopScan, ExternalConnect, ExternalDisconnect, ExternalRetry, ExternalForget, ExternalPermissionSettings,
    GaugeConnect, GaugeDisconnect, GaugeFormula, GaugeMaxPower, GaugeBoostStyle, GaugeBoostThreshold, GaugeGps, GaugeMaxInputPower,
    InductiveRefresh, InductivePair,
    MeterDetect, MeterPickPackage, MeterScan, MeterStop, MeterConnect, MeterFlash, MeterPhoneOta,
    MeterBluetoothPeers, MeterBluetoothPush, MeterPortDiagnostic,
    MeterActualSpeed, MeterCardCount, MeterOpacity, MeterKey, MeterPickAudio, MeterAudio, MeterCopyLog,
}

/** The UI captures parameters before opening its confirmation, including the connection revision. */
public data class DeviceHostCommand(val action: DeviceHostAction, val params: Map<String, String> = emptyMap())
public data class DeviceHostResult(val code: String = "", val acknowledged: Boolean = false)

public enum class DeviceExternalFamily(val supportsConnection: Boolean) {
    UNKNOWN(false), ANT(true), YANYANG(true), JBD(true), GUOXUAN(true), JIKONG(true), YADI(true), MINGTANG(true),
    LANBAO(true), LUXING(true), XINGHENG(false), ZHIBA(false), SHANCHONG(false), XIAOHA(false),
}
public data class DeviceExternalDevice(val id: String, val name: String, val family: DeviceExternalFamily, val rssi: Int? = null)
public data class DeviceExternalSnapshot(
    val devices: List<DeviceExternalDevice> = emptyList(), val remembered: DeviceExternalDevice? = null,
    val connected: Boolean = false, val scanning: Boolean = false, val busy: Boolean = false,
    val permissionGranted: Boolean = false, val bluetoothEnabled: Boolean = false, val locationEnabled: Boolean = true,
    val voltage: Double? = null, val current: Double? = null, val power: Double? = null,
    val deltaVoltage: Double? = null, val temperature: Double? = null, val chargeState: String = "",
    val error: String = "",
    val telemetryDevice: DeviceExternalDevice? = null, val connection: String = "DISCONNECTED",
    val vehicleAvailable: Boolean = false, val bluetoothSupported: Boolean = false, val locationRequired: Boolean = false,
    val stale: Boolean = false, val lastDataAtMs: Long = 0, val lastDataLabel: String = "",
)

public data class DeviceHostSnapshot(
    val controller: JsonObject = JsonObject(emptyMap()), val controllerRevision: String = "",
    val gauge: JsonObject = JsonObject(emptyMap()), val inductive: JsonObject = JsonObject(emptyMap()),
    val external: DeviceExternalSnapshot = DeviceExternalSnapshot(),
    val meter: JsonObject = JsonObject(emptyMap()),
    val powerFormula: String = "", val maxPowerW: Int = 8000, val maxInputPowerW: Int = 4000, val boostStyle: String = "warp", val boostThresholdW: Int = 5000, val useGpsAbove45: Boolean = false, val gpsMode: String = "off",
    val foreground: Boolean = true, val gpsPermissionDenied: Boolean = false,
)
