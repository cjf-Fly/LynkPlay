package com.shilapi.xcertplay.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Attaches to a hotspot that is already running on this device.
 *
 * The hotspot remains owned by the system. This manager only locates its interface and reads the
 * channel/security data that the public Android APIs expose. Some vendors hide the current SoftAP
 * configuration, in which case the caller-supplied credentials remain authoritative and the iAP2
 * channel is reported as zero ("auto").
 */
class ManualHotspotManager(
    context: Context,
    ssid: String,
    passphrase: String,
    band: ManualHotspotBand,
    channel: Int,
    security: ManualHotspotSecurity,
    private val onDiagnostic: (String) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
    preferredInterface: String? = null,
) : WirelessHotspotManager {
    private val appContext = context.applicationContext
    private val interfaces = ManualHotspotInterfaces(appContext, onDiagnostic, preferredInterface)
    private val waitLock = Object()
    private var confirmed: HotspotSelection? = null
    private var lastSampleLog = emptyList<String>()
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
        ?: throw IllegalStateException("WifiManager is unavailable")
    // 以下四项以车机当前运行的热点为准：start() 读到系统 AP 配置后会用真实值覆盖。
    // 保存值只作为"读不到系统配置"时的兜底，避免车主改过热点名/密码/频段后连不上。
    private var expectedSsid = ssid
    private var expectedPassphrase = passphrase
    private var expectedBand = band
    private var expectedChannel = channel
    private var expectedSecurity = security.toIap2Security()

    @Volatile
    private var closed = false

    init {
        // 允许留空：留空表示"跟随车机当前热点"，由 start() 从系统 AP 配置读取。
        require('\u0000' !in expectedSsid) { "ssid must not contain U+0000" }
        require('\u0000' !in expectedPassphrase) { "passphrase must not contain U+0000" }
        require(expectedPassphrase.isEmpty() || expectedPassphrase.length in 8..63) {
            "passphrase must be empty or between 8 and 63 characters"
        }
        require(expectedChannel in 0..196) { "channel must be 0 or in 1..196" }
        // 保存值为空时同样允许：密码与安全类型都可能从车机配置里读到。
        require(expectedSecurity != Iap2WirelessSecurity.NONE || expectedPassphrase.isEmpty()) {
            "passphrase must be empty for open manual hotspots"
        }
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ManualHotspotManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        val readConfiguration = readApConfiguration()
        val savedSsid = expectedSsid
        val companion = readConfiguration != null && savedSsid.isNotBlank() &&
            isFiveGhzCompanion(apSsid = readConfiguration.ssid, expectedSsid = savedSsid)
        if (readConfiguration == null && savedSsid.isBlank()) {
            throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_CONFIGURATION,
                "Neither the car hotspot configuration nor a saved hotspot name is available",
            )
        }
        // 车机当前热点才是唯一真相：车主改过名字/密码/频段后，保存值不该再挡住连接。
        if (readConfiguration != null && readConfiguration.ssid.isNotBlank()) {
            if (!companion && savedSsid.isNotBlank() && readConfiguration.ssid != savedSsid) {
                onDiagnostic("saved SSID '$savedSsid' differs from the active AP " +
                    "'${readConfiguration.ssid}'; following the active AP")
            }
            if (!companion) expectedSsid = readConfiguration.ssid
        }
        readConfiguration?.passphrase?.takeIf { it.isNotEmpty() }?.let { expectedPassphrase = it }
        // The Android configuration describes the 2.4 GHz network, so its channel, band and
        // frequency say nothing about the companion; only its security carries over.
        val apConfiguration = if (companion) null else readConfiguration
        if (companion) onDiagnostic("Manual hotspot uses the car's 5 GHz companion network of the configured hotspot")
        applyApConfiguration(apConfiguration)

        // 只在候选证据变化时记录，避免每 250ms 重复输出。
        val selected = ManualHotspotReadiness(
            sample = {
                interfaces.sample().also { snapshot ->
                    val messages = mutableListOf<String>()
                    selectHotspotInterface(snapshot, messages::add)
                    if (messages != lastSampleLog) {
                        messages.forEach(onDiagnostic)
                        lastSampleLog = messages
                    }
                }
            },
            cancelled = { closed || isCancelled() },
            pause = { millis -> synchronized(waitLock) { if (!closed && !isCancelled()) waitLock.wait(millis) } },
            log = {},
        ).await(timeoutMillis)
        confirmed = selected
        onDiagnostic("hotspot interface confirmed iface=${selected.name} index=${selected.index} atNs=${System.nanoTime()}")
        val network = NetworkInterface.getByName(selected.name)
        val localInterface = LocalHotspotInterface(selected.name, selected.address,
            runCatching { network?.hardwareAddress?.toMacAddressString() }.getOrNull()
                ?.takeUnless { it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
                ?: HotspotInterfaceBssid.read(selected.name))
        val connectionFrequency = if (companion) null else frequencyFromConnectionInfo()
        val scanFrequency = if (companion) null else frequencyFromScanResult(localInterface)
        val channel = observedManualHotspotChannel(
            apChannel = apConfiguration?.channel ?: 0,
            connectionFrequencyMHz = connectionFrequency,
            scanFrequencyMHz = scanFrequency,
            apFrequencyMHz = apConfiguration?.frequencyMHz,
        )
        val frequencyMHz = when {
            apConfiguration?.frequencyMHz != null -> apConfiguration.frequencyMHz
            connectionFrequency != null -> connectionFrequency
            scanFrequency != null -> scanFrequency
            else -> null
        }
        val security = expectedSecurity
        // Keep the existing IPv4-first endpoint selection and also publish the selected AP's
        // scoped IPv6 address, using the same dual-stack policy as existing Wi-Fi connections.
        val hostAddresses = network?.let {
            existingWifiHostAddresses(Collections.list(it.inetAddresses), selected.index)
        }?.takeIf { it.isNotEmpty() } ?: listOfNotNull(localInterface.hostAddress)
        onDiagnostic("Manual hotspot configReadable=${readConfiguration != null} " +
            "security=$security channelKnown=${channel > 0} " +
            "hardwareAddressKnown=${localInterface.hardwareAddress != null} iface=${localInterface.name} " +
            "family=${if (localInterface.hostAddress is Inet6Address) "IPv6" else "IPv4"} " +
            "mdnsFamilies=${hostAddresses.joinToString("+") { address -> if (address is Inet6Address) "IPv6" else "IPv4" }}")
        // 密码取自车机配置；读不到又确实需要密码时，才要求用户在设置里填一次。
        if (security != Iap2WirelessSecurity.NONE && expectedPassphrase.isEmpty()) {
            throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_CONFIGURATION,
                "Manual hotspot is secured but neither the car's passphrase nor a saved one is available")
        }

        if (channel == 0) {
            Log.w(
                TAG,
                "Could not read the active hotspot channel from Android public APIs; " +
                    "reporting iAP2 channel 0 (auto) instead of configured channel " +
                    "$expectedChannel",
            )
        }
        val observedBandLabel = wifiBandLabel(apConfiguration?.band)
        return WirelessHotspotInfo(
            ssid = expectedSsid,
            passphrase = expectedPassphrase,
            security = security,
            channel = channel,
            frequencyMHz = frequencyMHz,
            bssid = localInterface.hardwareAddress,
            interfaceName = localInterface.name,
            hostAddress = localInterface.hostAddress,
            hostAddresses = hostAddresses,
            bandLabel = when (expectedBand) {
                ManualHotspotBand.GHZ_2_4 -> "2.4 GHz"
                ManualHotspotBand.GHZ_5 -> "5 GHz"
                ManualHotspotBand.AUTO -> if (companion) "5 GHz" else
                    frequencyMHz?.let(::bandLabel) ?: observedBandLabel ?: "Auto"
            },
            backend = WirelessHotspotBackend.MANUAL_HOTSPOT,
        )
    }

    override fun validateReady() {
        val expected = confirmed ?: throw WirelessStartupException(
            WirelessStartupFailure.HOTSPOT_NOT_READY, "Hotspot network is not ready",
        )
        val current = selectHotspotInterface(interfaces.sample(), onDiagnostic)
        if (closed || isCancelled() || current == null || !expected.sameAddress(current)) {
            throw WirelessStartupException(WirelessStartupFailure.HOTSPOT_NOT_READY,
                "Hotspot interface or address changed before publication")
        }
    }

    override fun close() {
        closed = true
        synchronized(waitLock) { waitLock.notifyAll() }
        interfaces.close()
    }

    /**
     * 用实际 AP 配置覆盖保存值。与保存值不同只记诊断，不再中止启动：
     * 车主在车机里改过频段/信道/加密方式时，逐项比对只会得到"改了就永远连不上"。
     */
    private fun applyApConfiguration(configuration: ManualApConfiguration?) {
        configuration ?: return
        if (configuration.channel > 0 && configuration.channel != expectedChannel) {
            onDiagnostic("saved channel $expectedChannel differs from the active AP channel " +
                "${configuration.channel}; following the active AP")
            expectedChannel = configuration.channel
        }
        val actualBand = when (configuration.band) {
            1 -> ManualHotspotBand.GHZ_2_4
            2 -> ManualHotspotBand.GHZ_5
            else -> null
        }
        if (actualBand != null && expectedBand != ManualHotspotBand.AUTO && actualBand != expectedBand) {
            onDiagnostic("saved band differs from the active AP band " +
                "${wifiBandLabel(configuration.band)}; following the active AP")
            expectedBand = actualBand
        }
        // WPA2 vs WPA3 variants are fine: the live security is what the iPhone is told (see start()).
        if ((configuration.security == Iap2WirelessSecurity.NONE) != (expectedSecurity == Iap2WirelessSecurity.NONE)) {
            onDiagnostic("saved security $expectedSecurity differs from the active AP security " +
                "${configuration.security}; following the active AP")
            // 车机热点是开放的，就不要再把保存的密码递给 iPhone。
            if (configuration.security == Iap2WirelessSecurity.NONE) expectedPassphrase = ""
        }
        expectedSecurity = configuration.security
        val frequency = configuration.frequencyMHz ?: return
        val labelled = when (frequency) {
            in 2_400..2_500 -> ManualHotspotBand.GHZ_2_4
            in 5_150..5_895 -> ManualHotspotBand.GHZ_5
            else -> null
        }
        if (labelled != null && expectedBand != ManualHotspotBand.AUTO && labelled != expectedBand) {
            onDiagnostic("saved band differs from the active AP frequency ${frequency}MHz; following the active AP")
            expectedBand = labelled
        }
    }

    private fun frequencyFromConnectionInfo(): Int? {
        val connectionInfo = try {
            wifiManager.connectionInfo
        } catch (_: SecurityException) {
            null
        } ?: return null
        if (unquote(connectionInfo.ssid) != expectedSsid) return null
        return connectionInfo.frequency.takeIf { it > 0 }
    }

    private fun frequencyFromScanResult(localInterface: LocalHotspotInterface): Int? {
        val localBssid = localInterface.hardwareAddress ?: return null
        val scanResults = try {
            wifiManager.scanResults
        } catch (_: SecurityException) {
            return null
        }
        return scanResults.firstOrNull { result ->
            result.SSID == expectedSsid &&
                result.BSSID.equals(localBssid, ignoreCase = true) &&
                result.frequency > 0
        }?.frequency
    }

    @SuppressLint("PrivateApi")
    private fun readApConfiguration(): ManualApConfiguration? =
        readSoftApConfiguration() ?: readLegacyApConfiguration()

    @SuppressLint("PrivateApi")
    private fun readSoftApConfiguration(): ManualApConfiguration? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val method = WifiManager::class.java.getMethod("getSoftApConfiguration")
            val configuration = method.invoke(wifiManager) as? SoftApConfiguration
                ?: return null
            val ssid = configuration.ssid ?: return null
            val bandAndChannel = when {
                Build.VERSION.SDK_INT >= 36 -> {
                    val channels = configuration.channels
                    if (channels.size() == 0) null else channels.keyAt(0) to channels.valueAt(0)
                }
                else -> {
                    val band = (
                        SoftApConfiguration::class.java
                            .getMethod("getBand")
                            .invoke(configuration) as? Number
                        )?.toInt()
                    val channel = SoftApConfiguration::class.java
                        .getMethod("getChannel")
                        .invoke(configuration) as? Number
                    if (band == null || channel == null) null else band to channel.toInt()
                }
            }
            val band = bandAndChannel?.first
            val channel = bandAndChannel?.second ?: 0
            ManualApConfiguration(
                ssid = ssid,
                band = band,
                channel = channel,
                frequencyMHz = wifiChannelToFrequencyMhz(channel, band),
                security = mapSoftApSecurity(configuration.securityType),
                passphrase = readSoftApPassphrase(configuration),
            )
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun readLegacyApConfiguration(): ManualApConfiguration? {
        return try {
            val method = WifiManager::class.java.getMethod("getWifiApConfiguration")
            val configuration = method.invoke(wifiManager) as? WifiConfiguration
                ?: return null
            val ssid = unquote(configuration.SSID) ?: return null
            val channel = try {
                WifiConfiguration::class.java.getField("apChannel").getInt(configuration)
            } catch (_: ReflectiveOperationException) {
                0
            }
            val band = try {
                legacyHotspotBandToSoftApBand(WifiConfiguration::class.java.getField("apBand").getInt(configuration))
            } catch (_: ReflectiveOperationException) {
                null
            }
            ManualApConfiguration(
                ssid = ssid,
                band = band,
                channel = channel,
                frequencyMHz = wifiChannelToFrequencyMhz(channel, band),
                security = mapWifiConfigurationSecurity(configuration),
                passphrase = unquotePassphrase(configuration.preSharedKey),
            )
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun readSoftApPassphrase(configuration: SoftApConfiguration): String? = try {
        (SoftApConfiguration::class.java.getMethod("getPassphrase").invoke(configuration) as? String)
            ?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    /** preSharedKey 带引号保存；只剥引号，不做十六进制解码（密码本身可能就是纯 hex）。 */
    private fun unquotePassphrase(value: String?): String? {
        if (value.isNullOrEmpty()) return null
        return if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1).ifEmpty { null }
        } else {
            value
        }
    }

    private fun mapSoftApSecurity(securityType: Int): Iap2WirelessSecurity = when (securityType) {
        SoftApConfiguration.SECURITY_TYPE_OPEN -> Iap2WirelessSecurity.NONE
        SoftApConfiguration.SECURITY_TYPE_WPA2_PSK -> Iap2WirelessSecurity.WPA_WPA2
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION ->
            Iap2WirelessSecurity.WPA3_TRANSITION
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> Iap2WirelessSecurity.WPA3_ONLY
        else -> Iap2WirelessSecurity.WPA_WPA2
    }

    private fun mapWifiConfigurationSecurity(
        configuration: WifiConfiguration,
    ): Iap2WirelessSecurity {
        val keyManagement = configuration.allowedKeyManagement ?: return Iap2WirelessSecurity.NONE
        val open = keyManagement.get(WifiConfiguration.KeyMgmt.NONE)
        val wpa2 = keyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)
        val sae = keyManagement.get(WifiConfiguration.KeyMgmt.SAE)
        return when {
            open && !wpa2 && !sae -> Iap2WirelessSecurity.NONE
            wpa2 && sae -> Iap2WirelessSecurity.WPA3_TRANSITION
            wpa2 -> Iap2WirelessSecurity.WPA_WPA2
            sae -> Iap2WirelessSecurity.WPA3_ONLY
            else -> Iap2WirelessSecurity.WPA_WPA2
        }
    }

    private fun bandLabel(frequencyMHz: Int): String = when (frequencyMHz) {
        in 2400..2500 -> "2.4 GHz"
        in 5150..5895 -> "5 GHz"
        in 5925..7125 -> "6 GHz"
        else -> "Unknown band"
    }

    /**
     * Android reports SSIDs either as quoted UTF-8 text ("MyNet") or, when the name contains
     * characters that cannot be represented that way, as an unquoted hex byte string
     * (e.g. 4c594e4b26434f5f3036 for "LYNK&CO_06"). The car head-unit hotspot prefix contains
     * '&', so on some firmware the framework returns the hex form and a plain unquote leaves
     * the raw hex digits, which never match the saved human-readable name (#762 BX11).
     * Decode that hex form back to UTF-8 so both sides compare as the same text.
     */
    private fun unquote(value: String?): String? {
        if (value == null) return null
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            return value.substring(1, value.length - 1)
        }
        return decodeSsidHex(value) ?: value
    }

    private fun ByteArray.toMacAddressString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private class ManualApConfiguration(
        val ssid: String,
        val band: Int?,
        val channel: Int,
        val frequencyMHz: Int?,
        val security: Iap2WirelessSecurity,
        /** 车机保存的热点密码；读不到时为 null，此时才回落到设置里的值。 */
        val passphrase: String? = null,
    )

    private class LocalHotspotInterface(
        val name: String,
        val hostAddress: InetAddress,
        val hardwareAddress: String?,
    )

    internal companion object {
        private const val TAG = "xcertplay-usb"
        private val FIVE_GHZ_SUFFIXES = listOf("_5G", "-5G")

        /**
         * Some head units configure one hotspot name in Android and also broadcast a 5 GHz network
         * named after it with "_5G" and the same password (#617). Android only knows the first, so
         * choosing the second failed as a name mismatch.
         */
        fun isFiveGhzCompanion(apSsid: String, expectedSsid: String): Boolean =
            apSsid.isNotEmpty() && FIVE_GHZ_SUFFIXES.any { expectedSsid.equals(apSsid + it, ignoreCase = true) }

        /**
         * Android may report an SSID as unquoted hex bytes when the name has characters such as
         * '&' (car hotspot prefix "LYNK&CO_06"). Decode those bytes back to UTF-8 text so it can
         * be compared with the human-readable name saved in settings. Returns null when the
         * input is not an even-length all-hex string or does not decode to printable UTF-8.
         */
        internal fun decodeSsidHex(value: String): String? {
            if (value.length < 2 || value.length % 2 != 0) return null
            val bytes = ByteArray(value.length / 2)
            for (i in bytes.indices) {
                val hi = Character.digit(value[i * 2], 16)
                val lo = Character.digit(value[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return null
            if (text.any { it == '\uFFFD' || it < ' ' }) return null
            return text.ifEmpty { null }
        }
    }
}

private fun ManualHotspotSecurity.toIap2Security(): Iap2WirelessSecurity = when (this) {
    ManualHotspotSecurity.OPEN -> Iap2WirelessSecurity.NONE
    ManualHotspotSecurity.WPA2 -> Iap2WirelessSecurity.WPA_WPA2
    ManualHotspotSecurity.WPA3_TRANSITION -> Iap2WirelessSecurity.WPA3_TRANSITION
    ManualHotspotSecurity.WPA3 -> Iap2WirelessSecurity.WPA3_ONLY
}
