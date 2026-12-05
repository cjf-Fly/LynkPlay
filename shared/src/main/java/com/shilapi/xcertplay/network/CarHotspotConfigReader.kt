package com.shilapi.xcertplay.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity

/**
 * 读取车机当前热点（SoftAP）配置，供设置界面的「读取」按钮一键回填。
 *
 * 与 [ManualHotspotManager] 共用同一套读取与解码规则：同一个系统接口、同样的
 * 十六进制 SSID 还原、同样的密码剥引号处理。区别只在这里不涉及启动与接口探测。
 */
object CarHotspotConfigReader {
    data class Config(
        val ssid: String,
        val passphrase: String,
        val security: ManualHotspotSecurity,
    )

    fun read(context: Context): Config? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            ?: return null
        return readSoftAp(wifi) ?: readLegacy(wifi)
    }

    @SuppressLint("PrivateApi")
    private fun readSoftAp(wifi: WifiManager): Config? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val method = WifiManager::class.java.getMethod("getSoftApConfiguration")
            val configuration = method.invoke(wifi) as? SoftApConfiguration ?: return null
            val ssid = unquoteSsid(configuration.ssid) ?: return null
            val passphrase = runCatching {
                SoftApConfiguration::class.java.getMethod("getPassphrase").invoke(configuration) as? String
            }.getOrNull().unquotePassphrase().orEmpty()
            Config(
                ssid = ssid,
                passphrase = passphrase,
                security = when (configuration.securityType) {
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> ManualHotspotSecurity.WPA3
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> ManualHotspotSecurity.WPA3_TRANSITION
                    SoftApConfiguration.SECURITY_TYPE_WPA2_PSK -> ManualHotspotSecurity.WPA2
                    else -> if (passphrase.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2
                },
            )
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun readLegacy(wifi: WifiManager): Config? {
        return try {
            val method = WifiManager::class.java.getMethod("getWifiApConfiguration")
            val configuration = method.invoke(wifi) as? WifiConfiguration ?: return null
            val ssid = unquoteSsid(configuration.SSID) ?: return null
            val passphrase = configuration.preSharedKey.unquotePassphrase().orEmpty()
            val keyManagement = runCatching { configuration.allowedKeyManagement }.getOrNull()
            Config(
                ssid = ssid,
                passphrase = passphrase,
                security = mapLegacySecurity(keyManagement, passphrase),
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 与 [ManualHotspotManager] 一致：NONE 单独出现才算开放网络，
     * WPA2_PSK 与 SAE 同时置位代表 WPA2/WPA3 过渡模式。
     */
    private fun mapLegacySecurity(
        keyManagement: java.util.BitSet?,
        passphrase: String,
    ): ManualHotspotSecurity {
        if (keyManagement == null) {
            return if (passphrase.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2
        }
        val open = keyManagement.get(WifiConfiguration.KeyMgmt.NONE)
        val wpa2 = keyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)
        val sae = keyManagement.get(WifiConfiguration.KeyMgmt.SAE)
        return when {
            open && !wpa2 && !sae -> ManualHotspotSecurity.OPEN
            wpa2 && sae -> ManualHotspotSecurity.WPA3_TRANSITION
            sae -> ManualHotspotSecurity.WPA3
            wpa2 -> ManualHotspotSecurity.WPA2
            passphrase.isEmpty() -> ManualHotspotSecurity.OPEN
            else -> ManualHotspotSecurity.WPA2
        }
    }

    /**
     * Android 可能把含 `&` 等字符的 SSID 回读成未加引号的十六进制字节串
     * （车机热点前缀 `LYNK&CO_06` 就是这种情况），这里还原成明文再回填输入框。
     */
    private fun unquoteSsid(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            return raw.substring(1, raw.length - 1).ifEmpty { null }
        }
        return ManualHotspotManager.decodeSsidHex(raw) ?: raw
    }

    /** preSharedKey 带引号保存；只剥引号，不做十六进制解码（密码本身可能就是纯 hex）。 */
    private fun String?.unquotePassphrase(): String? {
        if (this.isNullOrEmpty()) return null
        return if (length >= 2 && first() == '"' && last() == '"') {
            substring(1, length - 1).ifEmpty { null }
        } else {
            this
        }
    }
}
