package com.fancywan.fabriclink.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.fancywan.fabriclink.FabricApp
import com.fancywan.fabriclink.api.AppError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Installs through a PackageInstaller session: the system asks the user to
 * confirm ([InstallResultReceiver] shows its dialog) and checks that the APK is
 * signed with the same key as the installed app. Before that, the APK must be
 * this app with a higher versionCode.
 */
class AndroidInstaller(context: Context) : PackageHandoff {
    private val app = context.applicationContext

    override suspend fun install(apk: File) = withContext(Dispatchers.IO) {
        val pm = app.packageManager
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(apk.path, 0)
            ?: throw AppError("update_invalid", "the download is not an Android package")
        if (archive.packageName != app.packageName) {
            throw AppError("update_invalid", "the package is ${archive.packageName}, not ${app.packageName}")
        }
        val installed = pm.getPackageInfo(app.packageName, 0)
        if (versionCode(archive) <= versionCode(installed)) {
            throw AppError("update_invalid", "the package (${versionCode(archive)}) is not newer than the installed version (${versionCode(installed)})")
        }
        try {
            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(app.packageName)
                setSize(apk.length())
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                // Mutable: the installer adds the status and the confirmation intent.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getBroadcast(app, id, Intent(app, InstallResultReceiver::class.java), flags)
                session.commit(status.intentSender)
            }
        } catch (e: IOException) {
            throw AppError("update_install", e.toString())
        } catch (e: SecurityException) {
            throw AppError("update_permission", e.toString())
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
}

/** The installer session's status: shows the confirmation, then reports the outcome. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = (context.applicationContext as? FabricApp)?.updater
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        Log.i("FabricLink", "update install status $status $message")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    updater?.installFinished(AppError("update_install", "no confirmation from the installer"))
                    return
                }
                try {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    updater?.installFinished(AppError("update_install", e.toString()))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> updater?.installFinished(null)
            PackageInstaller.STATUS_FAILURE_ABORTED -> updater?.installFinished(null, aborted = true)
            else -> updater?.installFinished(AppError("update_install", "installer status $status: $message"))
        }
    }
}
