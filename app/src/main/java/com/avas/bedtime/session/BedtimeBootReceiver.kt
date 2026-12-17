package com.avas.bedtime.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.avas.bedtime.AvaBedtimeApp
import com.avas.bedtime.data.NightProgressStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Only exported receiver. Handles BOOT_COMPLETED so alarms can be rebuilt.
 * Bedtime start / night flush stay on the non-exported [BedtimeAlarmReceiver].
 */
class BedtimeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "Boot completed — restoring bedtime schedules")
        val pending = goAsync()
        Thread({
            try {
                val settings = loadSettings(context)
                BedtimeService.applyStirSettings(settings)
                NightSummaryDispatcher.flushIfDueSync(context, settings)
                NightProgressStore(context).load()?.let { night ->
                    if (night.deadlineEpochMs > System.currentTimeMillis()) {
                        NightSummaryDispatcher.scheduleFlush(context, night.deadlineEpochMs)
                    }
                }
                if (settings.autoStartAtBedtime) {
                    BedtimeScheduler.reschedule(context, settings)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Boot handling failed", e)
            } finally {
                pending.finish()
            }
        }, "BedtimeBoot").start()
    }

    companion object {
        private const val TAG = "BedtimeBoot"

        internal fun loadSettings(context: Context) = try {
            val app = context.applicationContext as? AvaBedtimeApp
            if (app != null) {
                runBlocking(Dispatchers.IO) {
                    withTimeout(5_000) { app.settingsRepository.settings.first() }
                }
            } else {
                BedtimeService.latestSettings
            }
        } catch (e: Exception) {
            Log.w(TAG, "Settings load timed out — using last known", e)
            BedtimeService.latestSettings
        }
    }
}
