package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Car hotspot SSIDs with '&' are reported by Android as unquoted hex bytes (762 BX11). */
class ManualHotspotSsidHexTest {
    private fun utf8Hex(text: String): String =
        text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun decodesTheCarPrefixWithAmpersand() {
        val ssid = "LYNK&CO_06"
        assertEquals(ssid, ManualHotspotManager.decodeSsidHex(utf8Hex(ssid)))
    }

    @Test fun decodesCapitalHexDigits() {
        val ssid = "LYNK&CO_06-A1B2"
        assertEquals(ssid, ManualHotspotManager.decodeSsidHex(utf8Hex(ssid).uppercase()))
    }

    @Test fun plainNamesAreNotTreatedAsHex() {
        // "Car 5G" contains non-hex characters and a space.
        assertNull(ManualHotspotManager.decodeSsidHex("Car 5G"))
        // An odd-length hex-looking string is not valid either.
        assertNull(ManualHotspotManager.decodeSsidHex("abc"))
    }

    @Test fun hexThatDecodesToControlCharactersIsRejected() {
        // 0x00 0x01 -> control bytes, must not be rewritten into a bogus SSID.
        assertNull(ManualHotspotManager.decodeSsidHex("0001"))
    }

    @Test fun decodesNonAsciiText() {
        val ssid = "LYNK&CO_06车机"
        assertEquals(ssid, ManualHotspotManager.decodeSsidHex(utf8Hex(ssid)))
    }
}
