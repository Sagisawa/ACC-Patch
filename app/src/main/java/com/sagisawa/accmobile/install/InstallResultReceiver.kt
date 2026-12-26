package com.sagisawa.accmobile.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/**
 * Receives callbacks from PackageInstaller.Session and forwards confirmation intents / status.
 */
class InstallResultReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_INSTALL_RESULT = "com.sagisawa.accmobile.action.INSTALL_RESULT"
        @Volatile
        var listener: ((success: Boolean, message: String) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val statusMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                listener?.invoke(true, "安装成功")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                listener?.invoke(false, "已取消安装")
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                listener?.invoke(false, "签名冲突：请先卸载原版浏览器再安装修补版 ($statusMsg)")
            }
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                listener?.invoke(false, "安装包与当前设备不兼容 ($statusMsg)")
            }
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_INVALID -> {
                val hint = "（若使用小米 HyperOS/MIUI 等系统遇到分包安装失败，可点击【导出】生成 .apks 后用 SAI / Shizuku 安装）"
                listener?.invoke(false, "安装失败 (code=$status): $statusMsg $hint")
            }
            else -> {
                listener?.invoke(false, "安装失败 (code=$status): $statusMsg")
            }
        }
    }
}
