package com.nos486.smsbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** Permission / battery / app-settings helpers shared by the dashboard and the settings screen. */
object Setup {
    const val REQ_PERMS = 1

    fun granted(context: Context, p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    fun missingPermissions(context: Context): List<String> {
        val wanted = mutableListOf(
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.READ_PHONE_STATE,
        )
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        return wanted.filterNot { granted(context, it) }
    }

    fun requestPermissions(activity: Activity) {
        val missing = missingPermissions(activity)
        if (missing.isNotEmpty()) activity.requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    fun notificationsEnabled(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || NotificationManagerCompat.from(context).areNotificationsEnabled()

    @SuppressLint("BatteryLife")
    fun requestBatteryExemption(activity: Activity) {
        if (isIgnoringBatteryOptimizations(activity)) {
            Toast.makeText(activity, "بهینه‌سازی باتری از قبل خاموش است", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            activity.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
            )
        } catch (e: Exception) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    fun openAppInfo(activity: Activity) {
        activity.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
        )
    }
}
