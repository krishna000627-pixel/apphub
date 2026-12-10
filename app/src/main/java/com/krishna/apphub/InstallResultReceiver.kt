package com.krishna.apphub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast

/**
 * Receives PackageInstaller session callbacks so Android 12+ updates of apps owned by App Hub
 * finish silently without a confirmation dialog, while new installs or unowned apps open the
 * system confirmation sheet automatically.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val apkName = intent.getStringExtra(EXTRA_APK_NAME).orEmpty().ifBlank { "app" }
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
                Toast.makeText(context, "Updated $apkName", Toast.LENGTH_SHORT).show()
                onInstallSuccess?.invoke()
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // User dismissed the confirmation prompt; no error toast needed.
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val label = if (msg.isNotBlank()) "Install failed: $msg" else "Install failed ($status)"
                Toast.makeText(context, label, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val EXTRA_APK_NAME = "apk_name"
        @Volatile var onInstallSuccess: (() -> Unit)? = null
    }
}
