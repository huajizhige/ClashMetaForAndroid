package com.github.kr328.clash

import android.os.SystemClock
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ConnectionsDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class ConnectionsActivity : BaseActivity<ConnectionsDesign>() {
    override suspend fun main() {
        val design = ConnectionsDesign(this)
        setContentDesign(design)

        var lastRefreshMs = 0L

        suspend fun refreshNow(showError: Boolean = false) {
            if (!clashRunning) return
            try {
                val snapshot = try {
                    withClash { queryConnections() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Query connections failed", e)
                    if (showError) {
                        design.showExceptionToast(e)
                    }
                    return
                }
                design.patchSnapshot(snapshot)
            } finally {
                lastRefreshMs = SystemClock.elapsedRealtime()
            }
        }

        val refreshTicker = ticker(1000L)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.setAnimationsActive(true)
                            if (!clashRunning) finish() else refreshNow(showError = false)
                        }
                        Event.ActivityStop -> design.setAnimationsActive(false)
                        Event.ClashStart, Event.ProfileLoaded -> refreshNow(showError = false)
                        Event.ClashStop -> finish()
                        else -> Unit
                    }
                }
                design.requests.onReceive { req ->
                    when (req) {
                        ConnectionsDesign.Request.Refresh -> refreshNow(showError = true)
                        is ConnectionsDesign.Request.CloseOne -> {
                            if (clashRunning) {
                                var failed = false
                                val ok = try {
                                    withClash { closeConnection(req.id) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    failed = true
                                    Log.w("Close connection ${req.id} failed", e)
                                    design.showCloseFeedbackError(req.id, e)
                                    false
                                }
                                if (ok) {
                                    design.markDetailClosed(req.id)
                                    design.showCloseFeedback(req.id, R.string.connection_closed)
                                    refreshNow(showError = false)
                                } else {
                                    design.reEnableDetailClose(req.id)
                                    if (!failed) {
                                        design.showCloseFeedback(req.id, R.string.unavailable)
                                    }
                                }
                            } else {
                                design.reEnableDetailClose(req.id)
                            }
                        }
                        ConnectionsDesign.Request.CloseAll -> {
                            if (clashRunning) {
                                var failed = false
                                val ok = try {
                                    withClash { closeConnection("") }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    failed = true
                                    Log.w("Close all connections failed", e)
                                    design.showExceptionToast(e)
                                    false
                                }
                                if (ok) {
                                    design.showToast(R.string.all_connections_closed, ToastDuration.Short)
                                    refreshNow(showError = false)
                                } else if (!failed) {
                                    design.showToast(R.string.unavailable, ToastDuration.Short)
                                }
                            }
                        }
                    }
                }
                if (activityStarted && design.autoRefresh) {
                    refreshTicker.onReceive {
                        if (design.autoRefresh &&
                            lastRefreshMs > 0L &&
                            SystemClock.elapsedRealtime() - lastRefreshMs >= 800L
                        ) {
                            refreshNow(showError = false)
                        }
                    }
                }
            }
        }
    }
}
