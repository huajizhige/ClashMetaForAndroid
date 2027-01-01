package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.SettingsDesign
import com.github.kr328.clash.design.ui.ToastDuration
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import com.github.kr328.clash.design.R as DesignR

class SettingsActivity : BaseActivity<SettingsDesign>() {
    override suspend fun main() {
        val design = SettingsDesign(this)

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        SettingsDesign.Request.StartApp ->
                            startActivitySafe(AppSettingsActivity::class.intent)
                        SettingsDesign.Request.StartNetwork ->
                            startActivitySafe(NetworkSettingsActivity::class.intent)
                        SettingsDesign.Request.StartOverride ->
                            startActivitySafe(OverrideSettingsActivity::class.intent)
                        SettingsDesign.Request.StartMetaFeature ->
                            startActivitySafe(MetaFeatureSettingsActivity::class.intent)
                        SettingsDesign.Request.StartRules -> {
                            if (clashRunning) {
                                startActivitySafe(RulesActivity::class.intent)
                            } else {
                                design.showToast(DesignR.string.clash_not_running, ToastDuration.Short)
                            }
                        }
                    }
                }
            }
        }
    }
}