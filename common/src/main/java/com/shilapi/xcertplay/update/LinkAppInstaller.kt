package com.shilapi.xcertplay.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * 三方应用安装器 —— 独立于 LynkPlay 自更新，不改现有方法。
 *
 * 链路：GET 应用列表 JSON → 下载 APK（带进度）→ 安装。
 * 安装时伪装 installer 为 com.ecarx.deviceinfo.service，命中车机验证器规则③。
 *
 * 复用现有工具：UpdateClient.fetchText / UpdateClient.download / UpdateInstallResultReceiver。
 */
internal object LinkAppInstaller {
    private const val TAG = "LinkApp-Install"
    const val LIST_URL = "https://2973ip0403cy.vicp.fun/linkapp/app/list.json"
    private const val USER_AGENT = "LynkPlay-LinkAppInstaller/1.0"
    /** 伪装 installer：与 XSFDeviceService 同 uid（android.uid.system），命中验证器规则③。 */
    private const val INSTALLER_PACKAGE = "com.ecarx.deviceinfo.service"
    private const val INSTALL_REPLACE_EXISTING = 0x00000002

    /** 应用列表项（对应接口 data[] 字段）。 */
    data class LinkApp(
        val name: String,
        val packageName: String,
        val versionName: String,
        val apkPath: String,
        val md5: String,
        val description: String,
    ) {
        val label: String get() = if (description.isBlank()) name else "$name — $description"
    }

    /** 拉取应用列表（GET LIST_URL）。 */
    fun fetchAppList(): List<LinkApp> {
        val text = UpdateClient.fetchText(LIST_URL, "application/json", USER_AGENT)
        val root = JSONObject(text)
        if (!root.optBoolean("success", false)) {
            throw IllegalStateException(root.optString("message", "获取应用列表失败"))
        }
        val data = root.optJSONArray("data") ?: return emptyList()
        val apps = ArrayList<LinkApp>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val pkg = item.optString("package_name")
            val apk = item.optString("apk_path")
            if (name.isBlank() || pkg.isBlank() || apk.isBlank()) continue
            apps.add(
                LinkApp(
                    name = name,
                    packageName = pkg,
                    versionName = item.optString("version_name"),
                    apkPath = apk,
                    md5 = item.optString("md5"),
                    description = item.optString("description"),
                )
            )
        }
        return apps
    }

    /** 下载 APK 到私有目录；onProgress(written, total?) 供进度条刷新。返回目标文件。
     *  已缓存且 MD5 匹配则直接复用，不重新下载。 */
    fun download(context: Context, app: LinkApp, onProgress: (Long, Long?) -> Unit): File {
        val dir = File(context.filesDir, "linkapp")
        dir.mkdirs()
        val target = File(dir, "${app.packageName}-${app.versionName}.apk")
        // 已缓存且 MD5 匹配 → 直接用，不重下。
        if (target.isFile && target.length() > 0 && matchesMd5(target, app.md5)) {
            Log.i(TAG, "cache hit ${target.name} md5=${app.md5}")
            onProgress(target.length(), target.length())
            return target
        }
        // 缓存无效（不存在/MD5不符/接口没给md5但文件在）→ 重新下载。
        UpdateClient.download(app.apkPath, target, onProgress)
        return target
    }

    /** 校验文件 MD5 是否匹配。接口没给 md5 时返回 true。
     *  注意：md5 只作提示，不阻止安装（接口可能给占位 md5）。 */
    fun matchesMd5(file: File, expectMd5: String): Boolean {
        if (expectMd5.isBlank()) return true // 没给 md5：通过
        if (!file.isFile || file.length() == 0L) return false
        return try {
            val digest = java.security.MessageDigest.getInstance("MD5")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            val ok = actual.equals(expectMd5.trim(), ignoreCase = true)
            Log.i(TAG, "md5 check ${file.name} expect=$expectMd5 actual=$actual ok=$ok")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "md5 check failed", e)
            false
        }
    }

    /** 删除某 App 的本地缓存（用于 MD5 不符时清掉重下）。 */
    fun clearCache(context: Context, app: LinkApp) {
        val f = File(File(context.filesDir, "linkapp"), "${app.packageName}-${app.versionName}.apk")
        if (f.isFile) f.delete()
    }

    /**
     * 伪装 installer 安装（兼容 API 28+）。
     * - API 30+：SessionParams.setInstallerPackageName(INSTALLER_PACKAGE)。
     * - API 28/29：该方法不存在（NoSuchMethodError），改用 `pm install -i` shell 命令伪装。
     * 两者等效于 pm install -i com.ecarx.deviceinfo.service，命中验证器规则③。
     * @param appPackageName 被装 APK 的包名（取自接口 package_name，须与 APK manifest 一致）。
     */
    @Synchronized
    fun install(context: Context, apk: File, appPackageName: String): Boolean {
        // API 30+ 直接走 PackageInstaller + setInstallerPackageName。
        if (Build.VERSION.SDK_INT >= 30) return installViaSession(context, apk, appPackageName, spoof = true)
        // API 28/29：setInstallerPackageName 不存在，走 pm install -i shell（伪装 installer）。
        return installViaPmShell(context, apk, appPackageName)
    }

    /** API 30+ / fallback：PackageInstaller 会话。spoof=true 伪装 installer。 */
    private fun installViaSession(context: Context, apk: File, appPackageName: String, spoof: Boolean): Boolean {
        val installer = context.packageManager.packageInstaller
        var sessionId: Int? = null
        var committed = false
        return try {
            if (SessionInstallState.reconcile(context)?.pending == true) return true
            require(apk.isFile && apk.length() > 0) { "Missing link app APK" }
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            // ★ 被装 APK 的包名（不是 LynkPlay 自己的），否则 INSTALL_FAILED_INVALID_APK。
            params.setAppPackageName(appPackageName)
            params.setSize(apk.length())
            if (spoof) {
                // ★ 伪装 installer：命中验证器规则③（Debugtool install App ALLOW）。
                params.setInstallerPackageName(INSTALLER_PACKAGE)
            }
            allowReplacement(params)
            val id = installer.createSession(params)
            sessionId = id
            SessionInstallState.begin(context, id)
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val callback = PendingIntent.getBroadcast(
                    context, id,
                    Intent(context, UpdateInstallResultReceiver::class.java)
                        .setAction("${context.packageName}.UPDATE_INSTALL_RESULT"),
                    flags,
                )
                session.commit(callback.intentSender)
                committed = true
            }
            Log.i(TAG, "link app session committed id=$id spoof=$spoof pkg=$appPackageName")
            true
        } catch (failure: Exception) {
            if (committed) {
                Log.w(TAG, "committed but cleanup failed id=$sessionId", failure)
                return true
            }
            sessionId?.let {
                runCatching { installer.abandonSession(it) }
                SessionInstallState.result(context, it, PackageInstaller.STATUS_FAILURE)
            }
            Log.e(TAG, "link app install failed", failure)
            false
        }
    }

    /**
     * API 28/29 fallback：`pm install -i <installer> <apk>` shell 命令。
     * 等效 setInstallerPackageName 伪装，命中验证器规则③。
     * 关键点：pm(shell) 读不了 App 私有目录，必须先复制 APK 到 shell 可读的 /data/local/tmp/。
     * 失败时回落到 PackageInstaller Session（不伪装）。
     */
    private fun installViaPmShell(context: Context, apk: File, appPackageName: String): Boolean = try {
        require(apk.isFile && apk.length() > 0) { "Missing link app APK" }
        // 复制到 shell 可读位置：/data/local/tmp/（pm 以 shell 身份读不了 app_data_file）。
        val shellCopy = File("/data/local/tmp/linkapp_${appPackageName}_${apk.name}")
        try {
            apk.inputStream().use { input -> shellCopy.outputStream().use { input.copyTo(it) } }
            shellCopy.setReadable(true, false)
            Log.i(TAG, "copied apk to shell-readable ${shellCopy.absolutePath}")
        } catch (copyErr: Exception) {
            Log.w(TAG, "copy to /data/local/tmp failed, try direct path", copyErr)
        }
        val installPath = if (shellCopy.isFile && shellCopy.length() == apk.length()) shellCopy.absolutePath else apk.absolutePath
        Log.i(TAG, "API ${Build.VERSION.SDK_INT}: install via pm install -i $INSTALLER_PACKAGE")
        val process = Runtime.getRuntime().exec(
            arrayOf("pm", "install", "-r", "-i", INSTALLER_PACKAGE, installPath)
        )
        val output = process.inputStream.bufferedReader().readText()
        val error = process.errorStream.bufferedReader().readText()
        val code = process.waitFor()
        val ok = code == 0 && output.contains("Success", ignoreCase = true)
        Log.i(TAG, "pm install exit=$code out=$output err=$error ok=$ok")
        runCatching { shellCopy.delete() } // 装完清理临时副本
        if (ok) true else {
            // 回落 Session（不伪装）。
            Log.w(TAG, "pm install failed, fallback to PackageInstaller session (no spoof)")
            installViaSession(context, apk, appPackageName, spoof = false)
        }
    } catch (failure: Exception) {
        Log.e(TAG, "pm install -i failed, fallback to session", failure)
        installViaSession(context, apk, appPackageName, spoof = false)
    }

    /** 复用 SessionUpdateInstaller 的替换标志（隐藏 API）。 */
    private fun allowReplacement(params: PackageInstaller.SessionParams) {
        val field = PackageInstaller.SessionParams::class.java.getDeclaredField("installFlags")
            .apply { isAccessible = true }
        field.setInt(params, field.getInt(params) or INSTALL_REPLACE_EXISTING)
    }
}
