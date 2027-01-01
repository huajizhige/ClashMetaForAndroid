package com.github.kr328.clash.service.clash.module

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationFormatTest {
    @Test
    fun compactTrafficStripsBytesSuffix() {
        assertEquals("0 B", DynamicNotificationModule.compactTraffic("0 Bytes"))
        assertEquals("512 B", DynamicNotificationModule.compactTraffic("512 Bytes"))
        assertEquals("1.25 MB", DynamicNotificationModule.compactTraffic("1.25 MB"))
    }

    @Test
    fun compactHeaderSupportsFullAndShortUnits() {
        // Bytes stay "B" in both modes (never "BB")
        assertEquals("0B", DynamicNotificationModule.compactHeader("0 Bytes", fullUnit = true))
        assertEquals("0B", DynamicNotificationModule.compactHeader("0 Bytes", fullUnit = false))
        assertEquals("512B", DynamicNotificationModule.compactHeader("512 Bytes", fullUnit = true))
        assertEquals("512B", DynamicNotificationModule.compactHeader("512 Bytes", fullUnit = false))

        // Full units: KB / MB / GB
        assertEquals("1.5KB", DynamicNotificationModule.compactHeader("1.50 KB", fullUnit = true))
        assertEquals("5KB", DynamicNotificationModule.compactHeader("5.00 KB", fullUnit = true))
        assertEquals("12KB", DynamicNotificationModule.compactHeader("12.34 KB", fullUnit = true))
        assertEquals("9.4MB", DynamicNotificationModule.compactHeader("9.45 MB", fullUnit = true))
        assertEquals("256MB", DynamicNotificationModule.compactHeader("256.80 MB", fullUnit = true))
        assertEquals("2.3GB", DynamicNotificationModule.compactHeader("2.34 GB", fullUnit = true))
        assertEquals("15GB", DynamicNotificationModule.compactHeader("15.90 GB", fullUnit = true))

        // Compact units: K / M / G
        assertEquals("1.5K", DynamicNotificationModule.compactHeader("1.50 KB", fullUnit = false))
        assertEquals("5K", DynamicNotificationModule.compactHeader("5.00 KB", fullUnit = false))
        assertEquals("9.4M", DynamicNotificationModule.compactHeader("9.45 MB", fullUnit = false))
        assertEquals("256M", DynamicNotificationModule.compactHeader("256.80 MB", fullUnit = false))
        assertEquals("2.3G", DynamicNotificationModule.compactHeader("2.34 GB", fullUnit = false))
    }
}
