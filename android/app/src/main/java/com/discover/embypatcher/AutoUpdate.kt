package com.discover.embypatcher

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.Calendar
import java.util.concurrent.TimeUnit

/** Settings and scheduling of the automatic update at a chosen time of day. */
object AutoUpdate {
    const val PREF_ENABLED = "auto_update"
    const val PREF_HOUR = "auto_hour"
    const val PREF_MINUTE = "auto_minute"
    private const val WORK = "auto-emby-update"

    /** Makes WorkManager match the settings: one run per day, starting at the chosen time (or nothing when switched off). */
    fun apply(ctx: Context) {
        val prefs = ctx.getSharedPreferences("emby", Context.MODE_PRIVATE)
        val wm = WorkManager.getInstance(ctx)
        if (!prefs.getBoolean(PREF_ENABLED, false)) { wm.cancelUniqueWork(WORK); return }
        val delay = UpdateInfo.delayUntilNext(prefs.getInt(PREF_HOUR, 3), prefs.getInt(PREF_MINUTE, 0), Calendar.getInstance())
        val request = PeriodicWorkRequestBuilder<AutoUpdateWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        // UPDATE: a changed time replaces the schedule; an unchanged one (every app start) does not reset it.
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

/**
 * Downloads, patches and signs a newer Emby and hands it to Android. Without root, Shizuku or device owner
 * Android does not allow a silent install, so the last step is a tap on the install notification
 * (Android 12+ can skip it when this app installed Emby before, but that is up to the system).
 */
class AutoUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences("emby", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(AutoUpdate.PREF_ENABLED, false)) return Result.success()
        if (EmbyApp.state(ctx).kind != EmbyApp.Kind.PATCHED) return Result.success()
        val installed = prefs.getString("sha", null) ?: return Result.success()
        val check = Updater.check(Updater.apkName(), installed)
        check.newMarker?.let { prefs.edit().putString("sha", it).apply() }
        if (check.latest == null) return Result.retry()
        if (check.current != false) return Result.success()
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            note(R.string.auto_notif_failed_title, ctx.getString(R.string.auto_notif_permission))
            return Result.success()
        }
        if (!PatchPipeline.busy.compareAndSet(false, true)) return Result.retry()
        return try {
            val l = object : PatchPipeline.Listener {
                override fun log(message: String) { Log.i(TAG, message) }
                override fun progress(percent: Int, message: String) {}
                override fun handOff() {}
            }
            PatchPipeline.run(ctx, false, l)
            Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "Automatic update failed", e)
            note(R.string.auto_notif_failed_title, ctx.getString(R.string.auto_notif_failed_text, e.message ?: e.javaClass.simpleName))
            Result.success()
        } finally { PatchPipeline.busy.set(false) }
    }

    private fun note(title: Int, text: String) = EmbyUpdateWorker.notify(
        applicationContext, EmbyUpdateWorker.AUTO_CHANNEL, applicationContext.getString(R.string.auto_notif_channel),
        applicationContext.getString(title), text, EmbyUpdateWorker.AUTO_NOTIFICATION
    )

    companion object { private const val TAG = "AutoUpdate" }
}
