package net.christianbeier.droidvnc_ng.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import net.christianbeier.droidvnc_ng.InputService
import net.christianbeier.droidvnc_ng.MainService
import net.christianbeier.droidvnc_ng.server.MainServicePersistData

/**
 * Keep-alive helpers for MainService.
 *
 * OEM battery savers regularly kill the app process even though it runs a
 * foreground service, and the system's sticky-service restart is unreliable on
 * those builds. Two AlarmManager-based safety nets cover the remaining gaps:
 *
 *  - a one-shot restart alarm armed from onTaskRemoved(), for ROMs that kill
 *    the process when the user swipes the task away,
 *  - a self-re-arming watchdog alarm that periodically checks whether the
 *    server should be running and restarts it if not.
 *
 * The watchdog extinguishes itself: when the persisted last-active state is
 * false, the receiver does not re-arm, so a deliberate stop is respected.
 * Note that alarms do not survive "Force stop" from the app info screen by
 * design, and a force-stop is also what OEM "battery saver" actions typically
 * devolve into.
 */
object KeepAlive {

    private const val TAG = "KeepAlive"

    const val ACTION_RESTART = "net.christianbeier.droidvnc_ng.keepalive.RESTART"
    const val ACTION_WATCHDOG = "net.christianbeier.droidvnc_ng.keepalive.WATCHDOG"

    /**
     * How often the watchdog checks (and re-arms itself) while the server
     * should be running.
     */
    private const val WATCHDOG_INTERVAL_MILLIS = 15 * 60 * 1000L

    private fun pendingIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context.applicationContext, KeepAliveReceiver::class.java)
        intent.action = action
        return PendingIntent.getBroadcast(
            context.applicationContext,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun setAlarm(context: Context, action: String, delayMillis: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context, action)
        val at = android.os.SystemClock.elapsedRealtime() + delayMillis
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        } catch (e: SecurityException) {
            // exact alarms can be revoked at runtime, fall back to inexact
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    /**
     * Schedules a one-shot restart of the VNC server in about a second.
     * No-op if the server is still up when the alarm fires.
     */
    @JvmStatic
    fun scheduleRestart(context: Context) {
        Log.d(TAG, "scheduleRestart")
        setAlarm(context, ACTION_RESTART, 1000L)
    }

    /**
     * Arms the watchdog that periodically restarts the server if it should
     * be running but is not.
     */
    @JvmStatic
    fun armWatchdog(context: Context) {
        Log.d(TAG, "armWatchdog")
        setAlarm(context, ACTION_WATCHDOG, WATCHDOG_INTERVAL_MILLIS)
    }

    /**
     * Cancels both alarms.
     */
    @JvmStatic
    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, ACTION_RESTART))
        am.cancel(pendingIntent(context, ACTION_WATCHDOG))
    }
}

class KeepAliveReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "KeepAliveReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val action = intent.action
        Log.d(TAG, "onReceive: $action")

        val shouldBeRunning = MainServicePersistData.loadLastActiveState(appContext)

        if (KeepAlive.ACTION_WATCHDOG == action && !shouldBeRunning) {
            // user stopped the server on purpose, let the watchdog die out
            Log.d(TAG, "onReceive: server inactive, watchdog extinguishes")
            return
        }

        if (!shouldBeRunning) {
            return
        }

        if (!MainService.isServerActive()) {
            Log.i(TAG, "onReceive: server should run but does not, restarting")
            restartFromPersistedState(appContext)
        }

        if (KeepAlive.ACTION_WATCHDOG == action) {
            // keep watching as long as the server should run
            KeepAlive.armWatchdog(appContext)
        }
    }

    private fun restartFromPersistedState(context: Context) {
        val startIntent = MainServicePersistData.loadStartIntent(context)
        if (startIntent == null) {
            Log.e(TAG, "restartFromPersistedState: no persisted start intent")
            return
        }
        startIntent.setClass(context, MainService::class.java)

        if (Build.VERSION.SDK_INT >= 30 && !InputService.isConnected()) {
            // unattended start needs InputService on Android 11+, wait for it
            InputService.runWhenConnected {
                Log.i(TAG, "restartFromPersistedState: InputService up, starting MainService")
                startService(context, startIntent)
            }
        } else {
            startService(context, startIntent)
        }
    }

    private fun startService(context: Context, startIntent: Intent) {
        try {
            ContextCompat.startForegroundService(context, startIntent)
        } catch (e: Exception) {
            // Android 12+ can refuse background foreground-service starts;
            // a PendingIntent scheduled as a foreground service alarm is
            // delivered by the system and works in that case.
            Log.w(TAG, "startService: direct start refused, retrying via alarm: $e")
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context, 0, startIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    context, 0, startIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + 1000L,
                pi
            )
        }
    }
}
