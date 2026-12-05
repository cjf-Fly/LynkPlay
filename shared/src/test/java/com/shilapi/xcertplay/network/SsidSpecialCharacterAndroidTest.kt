package com.shilapi.xcertplay.network

import android.net.wifi.WifiConfiguration
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/**
 * 在真实 Android framework 实现（Robolectric android-all）上验证 `&` 的三件事：
 * 1) 存进 SharedPreferences 再读回是否还是原文；
 * 2) 系统把名字写成十六进制字节串时，按字符串比对会不会误判；
 * 3) 写回热点配置时会不会把那个十六进制串当成名字写进去。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE)
class SsidSpecialCharacterAndroidTest {

    private val ampersandSsid = "LYNK&CO_06"

    /** 762 固件上观测到的真实回读值。 */
    private val observedHex = "4c594e4b26434f5f3036"

    private val credentials =
        HotspotCredentials(ampersandSsid, "password1", ManualHotspotSecurity.WPA2)

    @Test
    fun sharedPreferencesRoundTripsTheAmpersand() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("xcertplay_airplay", 0)
        assertTrue(prefs.edit().putString("manual_hotspot_ssid", ampersandSsid).commit())

        assertEquals(ampersandSsid, prefs.getString("manual_hotspot_ssid", null))
        // 重新取一次实例，等价于进程重启后重新读 XML。
        val reopened = context.getSharedPreferences("xcertplay_airplay", 0)
        assertEquals(ampersandSsid, reopened.getString("manual_hotspot_ssid", null))
    }

    /** setter/getter 不做任何编码转换，变形只可能发生在系统序列化那一侧。 */
    @Test
    fun wifiConfigurationKeepsThePlainName() {
        val config = WifiConfiguration().apply { SSID = ampersandSsid }
        assertEquals(ampersandSsid, config.SSID)
        assertEquals(ampersandSsid, config.SSID.trim('"'))
    }

    /** hex 回读值 vs 明文保存值 → `matches()` 判不一致。 */
    @Test
    fun matchesTreatsHexReadbackAsADifferentNetwork() {
        val saved = WifiConfiguration().apply {
            SSID = observedHex
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK)
            preSharedKey = "password1"
        }
        assertFalse(CarHotspotConfigWrite.matches(saved, credentials))

        saved.SSID = ampersandSsid
        assertTrue(CarHotspotConfigWrite.matches(saved, credentials))
    }

    /** `writeApp` 用系统读回的 SSID 覆盖用户填的值：hex 就被当成名字写进去了。 */
    @Test
    fun writeAppCopiesTheHexReadbackIntoTheConfigurationItWrites() {
        val written = AtomicReference<WifiConfiguration?>()
        val logs = mutableListOf<String>()
        val outcome = CarHotspotConfigWrite.writeApp(
            credentials = credentials,
            newConfig = { WifiConfiguration() },
            write = { config -> written.set(config); true },
            readBack = {
                WifiConfiguration().apply {
                    SSID = observedHex
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK)
                    preSharedKey = "password1"
                }
            },
            log = { logs += it },
        )
        // 这就是"特殊字符被换了一种写法后又被当真的名字写回去"的完整链路。
        assertEquals(observedHex, written.get()?.SSID)
        assertTrue(outcome.result != null || written.get() != null)
    }

    /**
     * 系统读回带引号的形态时，`writeApp` 会把引号当成名字的一部分写回去。
     * 实测 `WifiSsid.createFromAsciiEncoded("\"LYNK&CO_06\"")` 的 octets 是
     * `22 4c59…3036 22`，首尾各多一个 0x22 —— 引号是 SSID 的真实字节，不是标记。
     */
    @Test
    fun quotedReadbackPropagatesTheQuotesIntoTheWrittenName() {
        val quotedName = "\"$ampersandSsid\""
        val written = AtomicReference<WifiConfiguration?>()
        CarHotspotConfigWrite.writeApp(
            credentials = credentials,
            newConfig = { WifiConfiguration() },
            write = { config -> written.set(config); true },
            readBack = {
                WifiConfiguration().apply {
                    SSID = quotedName
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK)
                    preSharedKey = "password1"
                }
            },
            log = { },
        )
        assertEquals(quotedName, written.get()?.SSID)
        // 与用户填的明文不是同一个名字
        assertFalse(written.get()?.SSID == ampersandSsid)
    }

    /** 带引号的保存值与明文系统值在 `matches()` 里判不一致。 */
    @Test
    fun matchesRejectsTheQuotedFormAgainstThePlainForm() {
        val saved = WifiConfiguration().apply {
            SSID = "\"$ampersandSsid\""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK)
            preSharedKey = "password1"
        }
        assertFalse(CarHotspotConfigWrite.matches(saved, credentials))
    }
}
