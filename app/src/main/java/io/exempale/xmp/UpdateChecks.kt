package io.exempale.xmp

import androidx.core.content.edit

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope

private const val UPDATE_CHANNEL = "xmp_updates"
private const val UPDATE_NOTIFICATION = 7481

internal fun scheduleUpdateChecks(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(UPDATE_CHANNEL, "Обновления XMP", NotificationManager.IMPORTANCE_HIGH)
    )
    val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(15, TimeUnit.MINUTES)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        "xmp-release-check", ExistingPeriodicWorkPolicy.KEEP, request
    )
}

class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = coroutineScope {
        val release = ReleaseUpdater(applicationContext, this).checkInBackground()
        if (release != null) notifyRelease(applicationContext, release)
        Result.success()
    }
}

private fun notifyRelease(context: Context, release: Release) {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val cache = context.getSharedPreferences("release_cache", 0)
    if (cache.getString("notifiedTag", null) == release.tag) return
    val intent = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    val action = PendingIntent.getActivity(context, 7481, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Доступно обновление XMP ${release.tag.removePrefix("v")}")
        .setContentText("Нажми, чтобы посмотреть изменения и установить обновление.")
        .setContentIntent(action)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .build()
    manager.notify(UPDATE_NOTIFICATION, notification)
    cache.edit { putString("notifiedTag", release.tag) }
}
