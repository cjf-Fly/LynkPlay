package com.shilapi.xcertplay.network

import android.content.Context
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

object CarHotspotSettings {
    private fun prefs(context: Context) = context.getSharedPreferences("diplay_car_hotspot", Context.MODE_PRIVATE)

    /**
     * 默认开启：点击连接就由控制器直接开启车机热点，不再要求车主先去设置里手动打开。
     * 关掉这个开关才回到"热点关着就提示手动打开"的旧行为。
     */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean("auto_enable", true)

    fun setEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean("auto_enable", enabled).apply()

    fun configWrite(context: Context): Boolean = prefs(context).getBoolean("config_write", false)

    fun setConfigWrite(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean("config_write", enabled).apply()

    // ---- 抢占式热点：连接时把车机热点改成固定名字，断开后还原 ----

    /** 默认开启。车主把车机热点改了名，iPhone 侧保存的网络就失效，固定名字可以避免反复重配。 */
    fun takeoverEnabled(context: Context): Boolean = prefs(context).getBoolean("takeover", true)

    fun setTakeoverEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean("takeover", enabled).apply()

    /** 抢占时使用的热点名。保持稳定，iPhone 才不会要求重新输入。 */
    fun takeoverSsid(context: Context): String =
        prefs(context).getString("takeover_ssid", DEFAULT_TAKEOVER_SSID)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_TAKEOVER_SSID

    fun setTakeoverSsid(context: Context, ssid: String) =
        prefs(context).edit().putString("takeover_ssid", ssid).apply()

    fun takeoverPassphrase(context: Context): String =
        prefs(context).getString("takeover_passphrase", DEFAULT_TAKEOVER_PASSPHRASE)
            ?.takeIf { it.length in 8..63 } ?: DEFAULT_TAKEOVER_PASSPHRASE

    fun setTakeoverPassphrase(context: Context, passphrase: String) =
        prefs(context).edit().putString("takeover_passphrase", passphrase).apply()

    const val DEFAULT_TAKEOVER_SSID = "LynkPlay-CarPlay"
    const val DEFAULT_TAKEOVER_PASSPHRASE = "lynkplay06"

    // Visibility is independent of the saved choice: ADB is only needed to grant permission.
    fun visible(bydAvailable: Boolean, access: LocalAdb.Access): Boolean =
        bydAvailable && (access == LocalAdb.Access.READY || access == LocalAdb.Access.NOT_APPROVED)

    fun shouldEnable(context: Context, wireless: Boolean, mode: WirelessHotspotMode): Boolean =
        enabled(context) && wireless && mode == WirelessHotspotMode.MANUAL

    /**
     * Set when the driver connects although Android reports the car hotspot off. Some firmware reports it off
     * while the car's own hotspot is on (Geely Galaxy E8, #604), and DiPlay then refused every connection.
     */
    fun offReportIgnored(context: Context): Boolean = prefs(context).getBoolean("ignore_off_report", false)

    fun setOffReportIgnored(context: Context, ignored: Boolean) =
        prefs(context).edit().putBoolean("ignore_off_report", ignored).apply()

    /**
     * Whether to treat the car hotspot as off, from Android's [state]. A report of "on" clears the driver's
     * choice, so a head unit whose report is right warns again the next time its hotspot really is off.
     */
    fun reportedOff(context: Context, state: Boolean?): Boolean {
        if (state == true) {
            if (offReportIgnored(context)) setOffReportIgnored(context, false)
            return false
        }
        return state == false && !offReportIgnored(context)
    }

    /**
     * Called when an attempt that connected past Android's "off" report found no hotspot. When Android still
     * reports it off, the report was right: a BYD DiLink 2.0 keeps its hotspot switch on but starts the hotspot
     * only once its own hotspot screen opens (#809). The driver's choice is dropped so the next attempt says the
     * hotspot is off instead of retrying for a minute. Returns true when it was dropped.
     */
    fun hotspotNeverCameUp(context: Context, state: Boolean?): Boolean {
        if (state != false || !offReportIgnored(context)) return false
        setOffReportIgnored(context, false)
        return true
    }
}
