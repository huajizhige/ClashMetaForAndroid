package com.github.kr328.clash.service.clash.module

import com.github.kr328.clash.core.util.trafficDownload
import com.github.kr328.clash.core.util.trafficUpload
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationFormatTest {
    @Test
    fun compactTrafficStripsBytesSuffix() {
        assertEquals("0 B", DynamicNotificationModule.compactTraffic("0 Bytes"))
        assertEquals("512 B", DynamicNotificationModule.compactTraffic("512 Bytes"))
        assertEquals("1.25 MiB", DynamicNotificationModule.compactTraffic("1.25 MiB"))
    }

    @Test
    fun compactHeaderSupportsFullShortIecAndCommaDecimalUnits() {
        // Bytes stay "B" in both modes (never "BB")
        assertEquals("0B", DynamicNotificationModule.compactHeader("0 Bytes", fullUnit = true))
        assertEquals("0B", DynamicNotificationModule.compactHeader("0 Bytes", fullUnit = false))
        assertEquals("512B", DynamicNotificationModule.compactHeader("512 Bytes", fullUnit = true))
        assertEquals("512B", DynamicNotificationModule.compactHeader("512 Bytes", fullUnit = false))

        // Production Traffic.kt IEC units: KiB / MiB / GiB
        assertEquals("0KB", DynamicNotificationModule.compactHeader("0.00 KiB", fullUnit = true))
        assertEquals("1.5KB", DynamicNotificationModule.compactHeader("1.50 KiB", fullUnit = true))
        assertEquals("5KB", DynamicNotificationModule.compactHeader("5.00 KiB", fullUnit = true))
        assertEquals("10KB", DynamicNotificationModule.compactHeader("10.00 KiB", fullUnit = true))
        assertEquals("12KB", DynamicNotificationModule.compactHeader("12.34 KiB", fullUnit = true))
        assertEquals("9MB", DynamicNotificationModule.compactHeader("9.05 MiB", fullUnit = true))
        assertEquals("9.1MB", DynamicNotificationModule.compactHeader("9.15 MiB", fullUnit = true))
        assertEquals("9.4MB", DynamicNotificationModule.compactHeader("9.45 MiB", fullUnit = true))
        assertEquals("256MB", DynamicNotificationModule.compactHeader("256.80 MiB", fullUnit = true))
        assertEquals("2.3GB", DynamicNotificationModule.compactHeader("2.34 GiB", fullUnit = true))
        assertEquals("15GB", DynamicNotificationModule.compactHeader("15.90 GiB", fullUnit = true))

        // Compact units: K / M / G
        assertEquals("0K", DynamicNotificationModule.compactHeader("0.00 KiB", fullUnit = false))
        assertEquals("1.5K", DynamicNotificationModule.compactHeader("1.50 KiB", fullUnit = false))
        assertEquals("5K", DynamicNotificationModule.compactHeader("5.00 KiB", fullUnit = false))
        assertEquals("10K", DynamicNotificationModule.compactHeader("10.00 KiB", fullUnit = false))
        assertEquals("9M", DynamicNotificationModule.compactHeader("9.05 MiB", fullUnit = false))
        assertEquals("9.1M", DynamicNotificationModule.compactHeader("9.15 MiB", fullUnit = false))
        assertEquals("9.4M", DynamicNotificationModule.compactHeader("9.45 MiB", fullUnit = false))
        assertEquals("256M", DynamicNotificationModule.compactHeader("256.80 MiB", fullUnit = false))
        assertEquals("2.3G", DynamicNotificationModule.compactHeader("2.34 GiB", fullUnit = false))

        // Comma-decimal locale inputs (e.g., ru / de / fr / vi)
        assertEquals("12MB", DynamicNotificationModule.compactHeader("12,34 MiB", fullUnit = true))
        assertEquals("12M", DynamicNotificationModule.compactHeader("12,34 MiB", fullUnit = false))
        assertEquals("9MB", DynamicNotificationModule.compactHeader("9,05 MiB", fullUnit = true))
        assertEquals("9M", DynamicNotificationModule.compactHeader("9,05 MiB", fullUnit = false))
        assertEquals("9,1MB", DynamicNotificationModule.compactHeader("9,15 MiB", fullUnit = true))
        assertEquals("9,1M", DynamicNotificationModule.compactHeader("9,15 MiB", fullUnit = false))
        assertEquals("1GB", DynamicNotificationModule.compactHeader("1,00 GiB", fullUnit = true))
        assertEquals("1G", DynamicNotificationModule.compactHeader("1,00 GiB", fullUnit = false))

        // Malformed / edge inputs return unchanged without throwing
        assertEquals("", DynamicNotificationModule.compactHeader("", fullUnit = true))
        assertEquals("invalid", DynamicNotificationModule.compactHeader("invalid", fullUnit = true))
        assertEquals("123 ", DynamicNotificationModule.compactHeader("123 ", fullUnit = true))
        assertEquals(" KiB", DynamicNotificationModule.compactHeader(" KiB", fullUnit = false))

        // End-to-end with Traffic.kt encoding (type 1=KiB, 2=MiB, 3=GiB in top 2 bits of 32-bit half)
        val down512KiB = (1L shl 30) or 512L // 512 hundredths = 5.12 KiB
        val up12MiB = (2L shl 30) or 1234L // 1234 hundredths = 12.34 MiB
        val packed = (up12MiB shl 32) or down512KiB
        assertEquals("5.12 KiB", packed.trafficDownload())
        assertEquals("12.34 MiB", packed.trafficUpload())
        assertEquals("5.1KB", DynamicNotificationModule.compactHeader(packed.trafficDownload(), fullUnit = true))
        assertEquals("12MB", DynamicNotificationModule.compactHeader(packed.trafficUpload(), fullUnit = true))
        assertEquals("12M", DynamicNotificationModule.compactHeader(packed.trafficUpload(), fullUnit = false))
    }
}
