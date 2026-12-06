package com.shilapi.xcertplay.network

import android.content.Context
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity

/**
 * 抢占式热点：连接前把车机热点改成固定名字/密码，断开后把车主原来的配置还回去。
 *
 * 为什么需要抢占：车机热点名会被 OTA、4S 店或别的应用改掉，iPhone 里保存的网络随之失效，
 * 用户就得重新输入名字和密码。固定一个名字，iPhone 侧永远不用重配。
 *
 * 与 HuaweiHiCar 的区别：它改成 `HiCar-xxx` 且会先关掉 Wi-Fi；这里只改热点配置，
 * 不动 Wi-Fi 开关，也不改频段/信道。
 */
object CarHotspotTakeover {

    /** 车机原来的热点配置，用于会话结束后还原。 */
    data class Snapshot(
        val ssid: String,
        val passphrase: String,
        val security: ManualHotspotSecurity,
    )

    /**
     * 读出车机当前热点配置并归一化 SSID：系统可能回读成带引号或十六进制字节串，
     * 直接原样写回去会把引号字节变成名字的一部分（见 `分支说明.md` 第 9 节）。
     */
    fun snapshot(context: Context, log: (String) -> Unit): Snapshot? {
        val credentials = CarHotspotConfigRead.read(context, log = log).credentials ?: return null
        val ssid = normalizeSsid(credentials.ssid) ?: return null
        return Snapshot(ssid, credentials.passphrase, credentials.security)
    }

    /**
     * 把关机热点改成 [ssid] / [passphrase]。返回备份，供 [restore] 使用；
     * 返回 null 表示没改成（不具备条件或写入被拒），此时不应继续按新名字等热点。
     */
    fun acquire(
        context: Context,
        ssid: String,
        passphrase: String,
        deadline: Long,
        log: (String) -> Unit,
    ): Snapshot? {
        if (ssid.isBlank() || ssid.toByteArray(Charsets.UTF_8).size > 32) {
            log("car hotspot takeover: '$ssid' is not a usable hotspot name")
            return null
        }
        if (passphrase.length !in 8..63) {
            log("car hotspot takeover: the fixed password must be 8-63 characters")
            return null
        }
        val current = snapshot(context, log)
        if (current != null && current.ssid == ssid) {
            log("car hotspot takeover: already named '$ssid'")
            return current
        }
        // 已经在广播的热点不会读取新配置：先停掉它，随后的启动流程才会按新名字重开。
        if (CarHotspotStatus.isEnabled(context) == true) {
            val stopped = CarHotspotTethering.stop(context, log = { log("car hotspot takeover: $it") })
            log(
                if (stopped) "car hotspot takeover: stopped the running hotspot to apply the name"
                else "car hotspot takeover: the running hotspot could not be stopped; it keeps its old name until it restarts",
            )
        }
        val outcome = CarHotspotConfigWrite.write(
            context,
            HotspotCredentials(ssid, passphrase, ManualHotspotSecurity.WPA2),
            deadline = deadline,
            renameSsid = true,
            log = log,
        )
        val written = outcome.result == CarHotspotConfigWrite.Result.WRITTEN &&
            outcome.ssid?.let { sameSsid(it, ssid) } == true
        if (!written) {
            log("car hotspot takeover: write rejected (${outcome.result.diagnostic})")
            return null
        }
        log("car hotspot takeover: renamed to '$ssid' (previous '${current?.ssid ?: "unknown"}')")
        return current
    }

    /** 把车主原配置写回去。热点已经关掉后再调用；失败只记日志，不影响主流程。 */
    fun restore(context: Context, backup: Snapshot?, log: (String) -> Unit) {
        if (backup == null) return
        val current = snapshot(context, { })
        if (current != null && sameSsid(current.ssid, backup.ssid)) {
            log("car hotspot takeover: '${backup.ssid}' already restored")
            return
        }
        val outcome = CarHotspotConfigWrite.write(
            context,
            HotspotCredentials(backup.ssid, backup.passphrase, backup.security),
            // 还原同样要带上 rename：不带时助手会保留当前（被抢占的）名字。
            renameSsid = true,
            log = { log("car hotspot takeover restore: $it") },
        )
        log("car hotspot takeover: restore '${backup.ssid}' -> ${outcome.result.diagnostic}")
    }

    private fun sameSsid(left: String, right: String): Boolean = normalizeSsid(left) == normalizeSsid(right)

    /** 剥掉系统加的双引号，并把十六进制回读值还原成明文。 */
    internal fun normalizeSsid(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val unquoted = if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }
        if (unquoted.isEmpty()) return null
        return ManualHotspotManager.decodeSsidHex(unquoted) ?: unquoted
    }
}
