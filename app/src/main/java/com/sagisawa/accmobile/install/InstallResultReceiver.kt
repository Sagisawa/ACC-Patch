package com.sagisawa.accmobile.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.sagisawa.accmobile.R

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
                listener?.invoke(true, context.getString(R.string.install_success))
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                listener?.invoke(false, context.getString(R.string.install_aborted))
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                listener?.invoke(false, context.getString(R.string.install_conflict, statusMsg))
            }
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                listener?.invoke(false, context.getString(R.string.install_incompatible, statusMsg))
            }
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_INVALID -> {
                val hint = context.getString(R.string.install_failed_rom_hint)
                listener?.invoke(false, context.getString(R.string.install_failed_with_hint, status, statusMsg, hint))
            }
            else -> {
                listener?.invoke(false, context.getString(R.string.install_failed_generic, status, statusMsg))
            }
        }
    }
}
