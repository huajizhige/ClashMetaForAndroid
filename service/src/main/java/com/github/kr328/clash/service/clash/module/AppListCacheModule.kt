package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.content.pm.PackageInfo
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

class AppListCacheModule(service: Service) : Module<Unit>(service) {
    private fun PackageInfo.uniqueUidName(): String =
        if (sharedUserId?.isNotBlank() == true) sharedUserId!! else packageName

    private fun reload() {
        val installed = service.packageManager.getInstalledPackages(0)
        val firstByKey = HashMap<String, PackageInfo>(installed.size)
        val duplicateKeys = HashSet<String>()

        for (info in installed) {
            if (info.applicationInfo == null) continue
            val key = info.uniqueUidName()
            if (firstByKey.containsKey(key)) {
                duplicateKeys.add(key)
            } else {
                firstByKey[key] = info
            }
        }

        val packages = ArrayList<Pair<Int, String>>(firstByKey.size)
        for ((key, info) in firstByKey) {
            val uid = info.applicationInfo!!.uid
            val name = if (key in duplicateKeys) key else info.packageName
            packages.add(uid to name)
        }

        Clash.notifyInstalledAppsChanged(packages)

        Log.d("Installed ${packages.size} packages cached")
    }

    override suspend fun run() {
        val packageChanged = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }

        while (true) {
            reload()

            packageChanged.receive()

            delay(TimeUnit.SECONDS.toMillis(10))
        }
    }
}