package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 直接执行 AOSP framework 里的 `android.net.wifi.WifiSsid`（@hide，走反射），
 * 看它把 `LYNK&CO_06` 这种名字转成字符串时到底输出什么形态。
 *
 * 只打印不断言：用真实 framework 代码替掉"我觉得应该是 hex"的猜测。
 * Android 8.1 的 API 是 createFromAsciiEncoded / createFromByteArray / createFromHex。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE)
class WifiSsidRealBehaviourTest {

    private val plain = "LYNK&CO_06"
    private val hex = "4c594e4b26434f5f3036"

    private fun reveal(label: String, value: Any?) {
        val text = value?.toString() ?: "null"
        val rendered = text.map { if (it.code in 32..126) it else '·' }.joinToString("")
        println("PROBE $label -> [$rendered] len=${text.length}")
    }

    private fun hexOf(value: Any?): String {
        val octets = value?.let {
            it.javaClass.getMethod("getOctets").invoke(it) as ByteArray
        } ?: return "null"
        return octets.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
    }

    @Test
    fun howTheFrameworkRendersTheAmpersandName() {
        val ssiClass = Class.forName("android.net.wifi.WifiSsid")

        val ascii = ssiClass.getMethod("createFromAsciiEncoded", String::class.java)
            .invoke(null, plain)
        reveal("createFromAsciiEncoded(\"LYNK&CO_06\").toString()", ascii)
        println("PROBE octets(ascii-encoded) = ${hexOf(ascii)}")

        val quoted = ssiClass.getMethod("createFromAsciiEncoded", String::class.java)
            .invoke(null, "\"LYNK&CO_06\"")
        reveal("createFromAsciiEncoded('\"LYNK&CO_06\"').toString()", quoted)
        println("PROBE octets(quoted) = ${hexOf(quoted)}")

        val raw = ssiClass.getMethod("createFromByteArray", ByteArray::class.java)
            .invoke(null, plain.toByteArray(Charsets.UTF_8))
        reveal("createFromByteArray(utf8).toString()", raw)
        println("PROBE octets(raw) = ${hexOf(raw)}")

        val fromHex = ssiClass.getMethod("createFromHex", String::class.java).invoke(null, hex)
        reveal("createFromHex(\"4c594e...\").toString()", fromHex)
        println("PROBE octets(fromHex) = ${hexOf(fromHex)}")

        val hexString = fromHex?.let {
            it.javaClass.getMethod("getHexString").invoke(it)
        }
        reveal("getHexString(fromHex)", hexString)

        // ↓ 以下是断言：把 framework 的真实行为固定下来，防止以后凭想象改代码。

        // 1) 含 '&' 的明文名字不会被 framework 转成十六进制，也不会被加引号。
        assertEquals(plain, ascii?.toString())
        assertEquals("4c594e4b26434f5f3036", hexOf(ascii))

        // 2) 带引号传进去，引号就成了 SSID 的真实字节（首尾各一个 0x22），长度多 2。
        assertEquals("\"$plain\"", quoted?.toString())
        assertEquals(12, quoted?.toString()?.length)
        val quotedOctets = hexOf(quoted)
        assertEquals("22", quotedOctets.substring(0, 2))
        assertEquals("22", quotedOctets.substring(quotedOctets.length - 2))

        // 3) 同样字节的不同入口，toString 结果一致（明文形态）。
        assertEquals(plain, raw?.toString())
        assertEquals(plain, fromHex?.toString())

        // 4) 十六进制形态只能通过 getHexString 显式取得。
        assertEquals("0x4c594e4b26434f5f3036", hexString?.toString())
    }
}
