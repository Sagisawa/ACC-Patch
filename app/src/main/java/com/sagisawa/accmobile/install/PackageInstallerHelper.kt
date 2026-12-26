package com.sagisawa.accmobile.install

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.sagisawa.accmobile.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Installs single APK or multiple Split APKs using Android's native PackageInstaller.Session API.
 */
object PackageInstallerHelper {

    suspend fun installApks(context: Context, apkFiles: List<File>, onLog: (String) -> Unit) =
        withContext(Dispatchers.IO) {
            require(apkFiles.isNotEmpty()) { context.getString(R.string.install_err_no_apks) }
            val totalSize = apkFiles.sumOf { it.length() }
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setSize(totalSize)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }

            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            val buf = ByteArray(64 * 1024)

            try {
                for (file in apkFiles) {
                    onLog(context.getString(R.string.log_install_write_session, file.name))
                    session.openWrite(file.name, 0, file.length()).use { out ->
                        file.inputStream().buffered().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        session.fsync(out)
                    }
                }

                val callbackIntent = Intent(context, InstallResultReceiver::class.java).apply {
                    action = InstallResultReceiver.ACTION_INSTALL_RESULT
                    setPackage(context.packageName)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)

                onLog(context.getString(R.string.log_install_commit))
                session.commit(pendingIntent.intentSender)
            } catch (e: Throwable) {
                runCatching { session.abandon() }
                throw e
            } finally {
                session.close()
            }
        }
}
