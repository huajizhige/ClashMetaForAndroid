package com.github.kr328.clash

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

        suspend fun refreshNow() {
            if (!clashRunning) return
            val snapshot = try {
                withClash { queryConnections() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Query connections failed", e)
                return
            }
            design.patchSnapshot(snapshot)
        }

        refreshNow()

        val refreshTicker = ticker(1000L)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.setAnimationsActive(true)
                            if (!clashRunning) finish() else refreshNow()
                        }
                        Event.ActivityStop -> design.setAnimationsActive(false)
                        Event.ClashStart, Event.ProfileLoaded -> refreshNow()
                        Event.ClashStop -> finish()
                        else -> Unit
                    }
                }
                design.requests.onReceive { req ->
                    when (req) {
                        ConnectionsDesign.Request.Refresh -> refreshNow()
                        is ConnectionsDesign.Request.CloseOne -> {
                            if (clashRunning) {
                                val ok = try {
                                    withClash { closeConnection(req.id) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w("Close connection ${req.id} failed", e)
                                    design.showExceptionToast(e)
                                    false
                                }
                                if (ok) {
                                    design.showToast(R.string.connection_closed, ToastDuration.Short)
                                } else {
                                    design.reEnableDetailClose(req.id)
                                }
                                refreshNow()
                            } else {
                                design.reEnableDetailClose(req.id)
                            }
                        }
                        ConnectionsDesign.Request.CloseAll -> {
                            if (clashRunning) {
                                val ok = try {
                                    withClash { closeConnection("") }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w("Close all connections failed", e)
                                    design.showExceptionToast(e)
                                    false
                                }
                                if (ok) {
                                    design.showToast(R.string.all_connections_closed, ToastDuration.Short)
                                }
                                refreshNow()
                            }
                        }
                    }
                }
                if (activityStarted && design.autoRefresh) {
                    refreshTicker.onReceive {
                        if (design.autoRefresh) {
                            refreshNow()
                        }
                    }
                }
            }
        }
    }
}
