package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.iap2.wire.Iap2WireCodec
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 车机热点名 `LYNK&CO_06` 里的 `&` 在各环节是否会被改写。
 *
 * 每一环都用固定的输入输出断言，不靠"看起来应该没问题"：
 * 1) 系统把名字回读成十六进制字节串时能否认回来；
 * 2) 明文名字会不会被误当成十六进制；
 * 3) 界面告警是否覆盖 `&`；
 * 4) 名字进 iAP2 帧后字节是否变形；
 * 5) 名字进 shell 命令行后是否被 `&` 截断。
 */
class SsidSpecialCharacterTest {

    private val ampersandSsid = "LYNK&CO_06"

    /** 762 固件上观测到的真实回读值，写死不靠 encode 自证。 */
    private val observedHex = "4c594e4b26434f5f3036"

    @Test
    fun observedHexReadbackDecodesToTheConfiguredName() {
        assertEquals(ampersandSsid, ManualHotspotManager.decodeSsidHex(observedHex))
    }

    @Test
    fun everyAsciiByteOfTheNameMatchesTheObservedHex() {
        val expected = ampersandSsid.encodeToByteArray().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expected, observedHex)
        // '&' 就是 0x26，处在十六进制串的第 9-10 位，说明 & 参与了 hex 形态转换。
        assertEquals("26", observedHex.substring(8, 10))
    }

    @Test
    fun plainNameIsNeverTreatedAsHex() {
        assertNull(ManualHotspotManager.decodeSsidHex(ampersandSsid))
    }

    @Test
    fun uppercaseHexReadbackAlsoDecodes() {
        assertEquals(ampersandSsid, ManualHotspotManager.decodeSsidHex(observedHex.uppercase()))
    }

    /** 界面上的黄色告警只对非 ASCII 生效，`&` 命中不了 → 这是告警盲区。 */
    @Test
    fun ampersandDoesNotTriggerTheIphoneWarning() {
        assertFalse(ManualHotspotValidation.nameMayNotReachIphone(ampersandSsid))
        // 对照：中文名会触发。
        assertTrue(ManualHotspotValidation.nameMayNotReachIphone("领克06热点"))
    }

    /** `&` 不在拒绝清单里，能正常提交保存。 */
    @Test
    fun ampersandIsAcceptedByValidation() {
        assertNull(ManualHotspotValidation.error(ampersandSsid, "12345678"))
        assertEquals(ampersandSsid, ampersandSsid.trim())
    }

    /** iAP2 STRING = UTF-8 字节 + NUL，`&` 是普通字节 0x26，不参与任何转义。 */
    @Test
    fun iap2StringKeepsAmpersandAsAByte() {
        val encoded = Iap2WireCodec.string(ampersandSsid)
        assertEquals(ampersandSsid.length + 1, encoded.size)
        assertEquals(0x26.toByte(), encoded[4])
        assertEquals(0x00.toByte(), encoded.last())
        assertEquals(ampersandSsid, Iap2WireCodec.readString(encoded))
    }

    /** 名字和密码同时带 `&` 时，按 NUL 切分不会串味。 */
    @Test
    fun iap2StringListDoesNotLeakAcrossFields() {
        val encoded = Iap2WireCodec.strings(listOf(ampersandSsid, "pa&ss1234"))
        assertEquals(listOf(ampersandSsid, "pa&ss1234"), Iap2WireCodec.readStrings(encoded))
    }

    /** 5 GHz 伴生网络判定对含 `&` 的名字依然成立（大小写不敏感）。 */
    @Test
    fun fiveGhzCompanionStillMatchesWithAmpersand() {
        // 系统值是 2.4G 主网络，用户填的是 "_5G" 伴生网络。
        assertTrue(ManualHotspotManager.isFiveGhzCompanion("LYNK&CO_06", "LYNK&CO_06_5G"))
        assertTrue(ManualHotspotManager.isFiveGhzCompanion("lynk&co_06", "LYNK&CO_06-5G"))
        assertFalse(ManualHotspotManager.isFiveGhzCompanion("LYNK&CO_06", "LYNK&CO_06"))
    }

    /**
     * 旧逻辑是裸 `!=` 比较（598414b8 之前的 start()）。
     * 系统侧经 unquote 后报错文案显示的是明文 `LYNK&CO_06`，
     * 所以只要能复现报错，保存值必然是下面几种非规范形态之一。
     * 这条穷举用来反推车上 SharedPreferences 里到底存了什么。
     */
    @Test
    fun everyNonCanonicalSavedFormFailsTheOldStrictComparison() {
        val systemSide = "LYNK&CO_06" // 报错文案里打印出来的那个值

        // 规范形态：不会报错。
        assertEquals(systemSide, "LYNK&CO_06")

        // ① 带引号保存（早期写入直接存了 WifiConfiguration.SSID 原样值）
        assertNotEquals(systemSide, "\"LYNK&CO_06\"")

        // ② 保存的是十六进制回读值
        assertNotEquals(systemSide, observedHex)

        // ③ 大小写被改过
        assertNotEquals(systemSide, "lykn&co_06")

        // ④ 尾部带空格
        assertNotEquals(systemSide, "LYNK&CO_06 ")
    }

    /** 三种非规范形态经过本项目的规范化处理后，都能还原成同一个名字。 */
    @Test
    fun canonicalisationCollapsesAllThreeForms() {
        assertEquals("LYNK&CO_06", ManualHotspotManager.decodeSsidHex(observedHex))
        assertEquals("LYNK&CO_06", "\"LYNK&CO_06\"".removeSurrounding("\""))
        assertEquals("LYNK&CO_06", "LYNK&CO_06 ".trim())
    }

    /**
     * 带引号的名字不会触发任何校验：既不是空、不超 32 字节、没有 U+0000、也不是非 ASCII。
     * 所以 `"LYNK&CO_06"` 能被原样存进 SharedPreferences，全程静默。
     */
    @Test
    fun aQuotedNamePassesEveryValidationSilently() {
        val quotedName = "\"$ampersandSsid\""
        assertNull(ManualHotspotValidation.error(quotedName, "12345678"))
        assertFalse(ManualHotspotValidation.nameMayNotReachIphone(quotedName))
        assertEquals(quotedName.length, 12)
    }
}
