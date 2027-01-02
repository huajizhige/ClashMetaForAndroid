package com.github.kr328.clash.service.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.service.ClashService
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.store.ServiceStore

/**
 * Low-power multi-layer background keep-alive scheduler dedicated to SOCKS mode (`ClashService`).
 * VPN mode (`TunService`) uses Android's system-managed `VpnService` lifecycle and is excluded.
 * Uses zero wake locks and zero wakeup alarms (`AlarmManager.ELAPSED_REALTIME` fallback +
 * optional `KeepAliveNotificationListenerService` anchor + `ConnectivityManager` PendingIntent
 * callback + persisted 30m `JobScheduler` watchdog + stepped restart backoff).
 */
object KeepAliveScheduler {
    const val MODE_CLASH = "clash"

    internal const val ACTION_HEARTBEAT = "com.github.kr328.clash.service.action.KEEP_ALIVE_HEARTBEAT"
    internal const val ACTION_RECOVERY_RETRY = "com.github.kr328.clash.service.action.KEEP_ALIVE_RECOVERY_RETRY"
    internal const val ACTION_NETWORK_CHECK = "com.github.kr328.clash.service.action.KEEP_ALIVE_NETWORK_CHECK"
    internal const val ACTION_PREFERENCE_CHANGED = "com.github.kr328.clash.service.action.KEEP_ALIVE_PREFERENCE_CHANGED"

    private const val HEARTBEAT_REQUEST_CODE = 0x4b41
    private const val RECOVERY_REQUEST_CODE = 0x4b42
    private const val NETWORK_REQUEST_CODE = 0x4b43
    internal const val WATCHDOG_JOB_ID = 0x4b41
    internal const val RECOVERY_JOB_ID = 0x4b42

    private const val FALLBACK_ALARM_INTERVAL_MS = 15 * 60_000L
    private const val WATCHDOG_JOB_INTERVAL_MS = 30 * 60_000L
    private const val RESTART_BACKOFF_WINDOW_MS = 10 * 60_000L
    private const val HEALTHY_RESET_UPTIME_MS = 3 * 60_000L
    private val RESTART_BACKOFF_DELAYS_MS = longArrayOf(0L, 5_000L, 15_000L, 45_000L, 120_000L)

    private const val NOTIFICATION_CHANNEL_ID = "clash_keep_alive_channel"
    private val NOTIFICATION_ID = R.id.nf_keep_alive_alert

    @Volatile private var serviceStartedElapsedMs: Long = 0L
    @Volatile private var lastNetworkCheckElapsedMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingInProcessRetry: Runnable? = null

    private fun isVpnActive(): Boolean = StatusProvider.serviceRunning && !StatusProvider.clashServiceRunning

    @Synchronized
    fun onServiceStarted(context: Context) {
        val app = context.applicationContext
        val store = ServiceStore(context)
        serviceStartedElapsedMs = SystemClock.elapsedRealtime()
        store.keepAliveMode = MODE_CLASH
        cancelRestartBlockedNotification(app)
        cancelRecoveryRetry(app)
        if (!store.keepAlive) {
            Log.d("KeepAlive: disabled by user")
            return
        }
        armAllLayers(app)
        Log.d("KeepAlive: armed for SOCKS mode (non-wakeup fallback=${FALLBACK_ALARM_INTERVAL_MS}ms, watchdog=${WATCHDOG_JOB_INTERVAL_MS}ms, anchorGranted=${KeepAliveNotificationListenerService.isPermissionGranted(app)})")
    }

    @Synchronized
    fun onServiceStopped(context: Context) {
        val app = context.applicationContext
        val store = ServiceStore(context)
        serviceStartedElapsedMs = 0L
        store.keepAliveMode = ""
        resetBackoff(store)
        disarmAllLayers(app)
        Log.d("KeepAlive: stopped cleanly")
    }

    @Synchronized
    fun onServiceUnexpectedDestroy(context: Context) {
        val app = context.applicationContext
        val store = ServiceStore(context)
        serviceStartedElapsedMs = 0L
        if (!store.keepAlive || store.keepAliveMode != MODE_CLASH || !StatusProvider.shouldStartClashOnBoot) {
            disarmAllLayers(app)
            return
        }
        if (isVpnActive()) {
            store.keepAliveMode = ""
            disarmAllLayers(app)
            return
        }
        Log.w("KeepAlive: ClashService destroyed unexpectedly, scheduling recovery")
        armAllLayers(app)
        scheduleRecoveryRetry(app, computeNextRestartDelayMs(store).coerceAtLeast(3_000L))
    }

    @Synchronized
    fun onTaskRemoved(context: Context) {
        val app = context.applicationContext
        val store = ServiceStore(context)
        if (!store.keepAlive || store.keepAliveMode != MODE_CLASH) return
        armAllLayers(app)
        Log.d("KeepAlive: task removed, keep-alive layers reinforced")
    }

    fun requestApply(context: Context) {
        val app = context.applicationContext
        app.sendBroadcast(Intent(app, KeepAliveReceiver::class.java).setAction(ACTION_PREFERENCE_CHANGED))
    }

    @Synchronized
    fun applyPreference(context: Context) {
        val app = context.applicationContext
        val store = ServiceStore(app)
        if (!store.keepAlive) {
            disarmAllLayers(app)
            Log.d("KeepAlive: disabled by preference, released all keep-alive resources")
            return
        }
        if (!StatusProvider.clashServiceRunning || store.keepAliveMode != MODE_CLASH) {
            Log.d("KeepAlive: enabled by preference, waiting for SOCKS service to start")
            return
        }
        armAllLayers(app)
        Log.d("KeepAlive: enabled by preference for active SOCKS service")
    }

    @Synchronized
    fun shouldHoldSystemAnchor(context: Context): Boolean {
        val store = ServiceStore(context.applicationContext)
        if (!store.keepAlive || store.keepAliveMode != MODE_CLASH || isVpnActive()) return false
        return StatusProvider.clashServiceRunning || StatusProvider.shouldStartClashOnBoot
    }

    @Synchronized
    fun onSystemAnchorConnected(context: Context): Boolean {
        val app = context.applicationContext
        val store = ServiceStore(app)
        if (!store.keepAlive || store.keepAliveMode != MODE_CLASH) return false
        if (isVpnActive()) {
            store.keepAliveMode = ""
            disarmAllLayers(app)
            return false
        }
        if (!StatusProvider.clashServiceRunning && !StatusProvider.shouldStartClashOnBoot) return false
        onCheckAlive(app, "system_anchor", allowImmediate = true)
        return true
    }

    @Synchronized
    fun onNetworkCallbackEvent(context: Context) {
        if (StatusProvider.clashServiceRunning) {
            maybeResetBackoffIfHealthy(context)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastNetworkCheckElapsedMs < 10_000L) return
        lastNetworkCheckElapsedMs = now
        onCheckAlive(context, "network_callback", allowImmediate = true)
    }

    @Synchronized
    fun onCheckAlive(
        context: Context,
        source: String,
        allowImmediate: Boolean = true,
        ignoreDelay: Boolean = false,
        resetBackoff: Boolean = false,
    ) {
        val app = context.applicationContext
        val store = ServiceStore(app)
        if (!store.keepAlive) {
            Log.d("KeepAlive[$source]: disabled, disarming")
            disarmAllLayers(app)
            return
        }
        val mode = store.keepAliveMode
        if (mode != MODE_CLASH || !StatusProvider.shouldStartClashOnBoot) {
            Log.d("KeepAlive[$source]: no active SOCKS service expected (mode=$mode, bootLock=${StatusProvider.shouldStartClashOnBoot}), disarming")
            disarmAllLayers(app)
            return
        }
        if (isVpnActive()) {
            Log.d("KeepAlive[$source]: VPN service is active, detaching SOCKS keep-alive")
            store.keepAliveMode = ""
            disarmAllLayers(app)
            return
        }
        if (StatusProvider.clashServiceRunning) {
            maybeResetBackoffIfHealthy(app)
            cancelRestartBlockedNotification(app)
            armAllLayers(app)
            return
        }
        if (resetBackoff) resetBackoff(store)

        val delayMs = if (ignoreDelay || resetBackoff) 0L else computeNextRestartDelayMs(store)
        if (!allowImmediate || delayMs > 0L) {
            val effectiveDelay = delayMs.coerceAtLeast(3_000L)
            Log.i("KeepAlive[$source]: SOCKS service stopped, scheduling backoff recovery in ${effectiveDelay}ms (recentRestarts=${store.keepAliveRestartCount})")
            scheduleRecoveryRetry(app, effectiveDelay)
            scheduleFallbackAlarm(app)
            ensureWatchdogJob(app)
            return
        }

        Log.i("KeepAlive[$source]: SOCKS service is not running, restarting now")
        recordRestartAttempt(store)
        if (!startClashService(app)) scheduleRecoveryJob(app, 15_000L)
        armAllLayers(app)
    }

    private fun armAllLayers(app: Context) {
        scheduleFallbackAlarm(app)
        ensureWatchdogJob(app)
        registerNetworkCallback(app)
        KeepAliveNotificationListenerService.requestRebindCompat(app)
    }

    private fun disarmAllLayers(app: Context) {
        cancelFallbackAlarm(app)
        cancelRecoveryRetry(app)
        cancelJobs(app)
        unregisterNetworkCallback(app)
        cancelRestartBlockedNotification(app)
        KeepAliveNotificationListenerService.requestUnbindIfConnected()
    }

    private fun maybeResetBackoffIfHealthy(context: Context) {
        val startedAt = serviceStartedElapsedMs
        if (startedAt <= 0L || SystemClock.elapsedRealtime() - startedAt < HEALTHY_RESET_UPTIME_MS) return
        val store = ServiceStore(context.applicationContext)
        if (store.keepAliveRestartCount != 0) {
            resetBackoff(store)
            Log.d("KeepAlive: SOCKS service healthy for >=3min, reset restart backoff")
        }
    }

    private fun computeNextRestartDelayMs(store: ServiceStore): Long {
        val now = System.currentTimeMillis()
        val windowStart = store.keepAliveRestartWindowStart
        val count = if (windowStart <= 0L || now < windowStart || now - windowStart > RESTART_BACKOFF_WINDOW_MS) 0
        else store.keepAliveRestartCount.coerceAtLeast(0)
        return RESTART_BACKOFF_DELAYS_MS[count.coerceAtMost(RESTART_BACKOFF_DELAYS_MS.lastIndex)]
    }

    private fun recordRestartAttempt(store: ServiceStore) {
        val now = System.currentTimeMillis()
        val windowStart = store.keepAliveRestartWindowStart
        if (windowStart <= 0L || now < windowStart || now - windowStart > RESTART_BACKOFF_WINDOW_MS) {
            store.keepAliveRestartWindowStart = now
            store.keepAliveRestartCount = 1
        } else {
            store.keepAliveRestartCount = (store.keepAliveRestartCount + 1).coerceAtMost(10)
        }
    }

    private fun resetBackoff(store: ServiceStore) {
        store.keepAliveRestartWindowStart = 0L
        store.keepAliveRestartCount = 0
    }

    private fun startClashService(context: Context): Boolean = try {
        context.startForegroundServiceCompat(ClashService::class.intent)
        true
    } catch (e: Exception) {
        Log.e("KeepAlive: unable to restart SOCKS service: ${e.message}", e)
        notifyRestartBlocked(context)
        false
    }

    private fun broadcastPendingIntent(context: Context, action: String, requestCode: Int, mutable: Boolean = false): PendingIntent =
        PendingIntent.getBroadcast(
            context, requestCode, Intent(context, KeepAliveReceiver::class.java).setAction(action),
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT, mutable = mutable),
        )

    private fun scheduleNonWakeupAlarm(context: Context, delayMs: Long, operation: PendingIntent): Boolean {
        val alarmManager = context.getSystemService<AlarmManager>() ?: return false
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, triggerAt, operation)
            } else {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME, triggerAt, operation)
            }
            true
        } catch (e: Exception) {
            Log.w("KeepAlive: unable to schedule non-wakeup alarm: ${e.message}", e)
            false
        }
    }

    private fun scheduleFallbackAlarm(context: Context) {
        scheduleNonWakeupAlarm(context, FALLBACK_ALARM_INTERVAL_MS, broadcastPendingIntent(context, ACTION_HEARTBEAT, HEARTBEAT_REQUEST_CODE))
    }

    private fun cancelFallbackAlarm(context: Context) {
        context.getSystemService<AlarmManager>()?.cancel(broadcastPendingIntent(context, ACTION_HEARTBEAT, HEARTBEAT_REQUEST_CODE))
    }

    private fun scheduleRecoveryRetry(context: Context, delayMs: Long) {
        val app = context.applicationContext
        pendingInProcessRetry?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingInProcessRetry = null
            onCheckAlive(app, "inproc_recovery_retry", allowImmediate = true, ignoreDelay = true)
        }
        pendingInProcessRetry = task
        mainHandler.postDelayed(task, delayMs)

        val op = broadcastPendingIntent(app, ACTION_RECOVERY_RETRY, RECOVERY_REQUEST_CODE)
        if (!scheduleNonWakeupAlarm(app, delayMs, op)) scheduleRecoveryJob(app, delayMs)
    }

    private fun cancelRecoveryRetry(context: Context) {
        pendingInProcessRetry?.let(mainHandler::removeCallbacks)
        pendingInProcessRetry = null
        context.getSystemService<AlarmManager>()?.cancel(broadcastPendingIntent(context, ACTION_RECOVERY_RETRY, RECOVERY_REQUEST_CODE))
        context.getSystemService<JobScheduler>()?.cancel(RECOVERY_JOB_ID)
    }

    private fun ensureWatchdogJob(context: Context) {
        val jobScheduler = context.getSystemService<JobScheduler>() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val existing = jobScheduler.getPendingJob(WATCHDOG_JOB_ID)
            if (existing != null && existing.intervalMillis == WATCHDOG_JOB_INTERVAL_MS) return
        }
        val jobInfo = JobInfo.Builder(WATCHDOG_JOB_ID, ComponentName(context, KeepAliveJobService::class.java))
            .setPeriodic(WATCHDOG_JOB_INTERVAL_MS).setPersisted(true).build()
        runCatching { jobScheduler.schedule(jobInfo) }
            .onFailure { Log.w("KeepAlive: unable to schedule watchdog job: ${it.message}", it) }
    }

    private fun scheduleRecoveryJob(context: Context, delayMs: Long) {
        val jobScheduler = context.getSystemService<JobScheduler>() ?: return
        val jobInfo = JobInfo.Builder(RECOVERY_JOB_ID, ComponentName(context, KeepAliveJobService::class.java))
            .setMinimumLatency(delayMs).setOverrideDeadline(delayMs + 30_000L).build()
        runCatching { jobScheduler.schedule(jobInfo) }
            .onFailure { Log.w("KeepAlive: unable to schedule recovery job: ${it.message}", it) }
    }

    private fun cancelJobs(context: Context) {
        context.getSystemService<JobScheduler>()?.apply { cancel(WATCHDOG_JOB_ID); cancel(RECOVERY_JOB_ID) }
    }

    private fun registerNetworkCallback(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val cm = context.getSystemService<ConnectivityManager>() ?: return
        val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        runCatching { cm.registerNetworkCallback(req, broadcastPendingIntent(context, ACTION_NETWORK_CHECK, NETWORK_REQUEST_CODE, mutable = true)) }
            .onFailure { Log.w("KeepAlive: unable to register network recovery callback: ${it.message}") }
    }

    private fun unregisterNetworkCallback(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val cm = context.getSystemService<ConnectivityManager>() ?: return
        runCatching { cm.unregisterNetworkCallback(broadcastPendingIntent(context, ACTION_NETWORK_CHECK, NETWORK_REQUEST_CODE, mutable = true)) }
    }

    private fun cancelRestartBlockedNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun notifyRestartBlocked(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.keep_alive_channel))
                .setDescription(context.getString(R.string.keep_alive_channel_description)).build()
        )
        val contentIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID,
            Intent().setComponent(Components.MAIN_ACTIVITY)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT),
        )
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo_service).setColor(context.getColorCompat(R.color.color_clash))
            .setContentTitle(context.getString(R.string.keep_alive_restart_failed_title))
            .setContentText(context.getString(R.string.keep_alive_restart_failed_text))
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(contentIntent).build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w("KeepAlive: unable to post restart failure notification: ${e.message}", e)
        }
    }
}
