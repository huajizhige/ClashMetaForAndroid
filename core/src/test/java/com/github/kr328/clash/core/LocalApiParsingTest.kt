package com.github.kr328.clash.core

import com.github.kr328.clash.core.bridge.ClashException
import com.github.kr328.clash.core.bridge.LocalApiResponse
import com.github.kr328.clash.core.model.ConnectionItem
import com.github.kr328.clash.core.util.trafficDownload
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.core.util.trafficUpload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale

class LocalApiParsingTest {
    @Test
    fun localApiResponsePreservesStatusDataAndError() {
        val ok = LocalApiResponse(200, """{"ok":true}""", null)
        assertTrue(ok.isSuccessful)
        assertEquals("""{"ok":true}""", Clash.requireLocalApiSuccess("GET", "/rules", ok))

        val noContent = LocalApiResponse(204, "", null)
        assertTrue(noContent.isSuccessful)
        assertEquals("", Clash.requireLocalApiSuccess("PATCH", "/rules/disable", noContent))

        val badReq = LocalApiResponse(400, """{"message":"Body invalid"}""", null)
        assertFalse(badReq.isSuccessful)
        try {
            Clash.requireLocalApiSuccess("PATCH", "/rules/disable", badReq)
            fail("expected ClashException on HTTP 400")
        } catch (e: ClashException) {
            assertTrue(e.message!!.contains("HTTP 400"))
            assertTrue(e.message!!.contains("Body invalid"))
        }

        val transportErr = LocalApiResponse(0, "", "context deadline exceeded")
        assertFalse(transportErr.isSuccessful)
        try {
            Clash.requireLocalApiSuccess("GET", "/connections", transportErr)
            fail("expected ClashException on transport error")
        } catch (e: ClashException) {
            assertTrue(e.message!!.contains("context deadline exceeded"))
        }

        // Empty body omits trailing colon, >256 body truncates, 199/300 boundaries and code=200 + error fail.
        try {
            Clash.requireLocalApiSuccess("GET", "/x", LocalApiResponse(500, "   ", null))
            fail("expected ClashException on HTTP 500")
        } catch (e: ClashException) {
            assertEquals("Local API GET /x returned HTTP 500", e.message)
        }

        val longBody = "A".repeat(400)
        try {
            Clash.requireLocalApiSuccess("POST", "/y", LocalApiResponse(502, longBody, null))
            fail("expected ClashException on HTTP 502")
        } catch (e: ClashException) {
            val expectedPrefix = "Local API POST /y returned HTTP 502: "
            assertTrue(e.message!!.startsWith(expectedPrefix))
            assertEquals(256, e.message!!.length - expectedPrefix.length)
        }

        for (code in listOf(199, 300)) {
            try {
                Clash.requireLocalApiSuccess("GET", "/b", LocalApiResponse(code, "edge", null))
                fail("expected ClashException on HTTP $code")
            } catch (e: ClashException) {
                assertTrue(e.message!!.contains("HTTP $code"))
            }
        }

        try {
            Clash.requireLocalApiSuccess("GET", "/e", LocalApiResponse(200, "{}", "partial read"))
            fail("expected ClashException on code=200 with non-null error")
        } catch (e: ClashException) {
            assertTrue(e.message!!.contains("partial read"))
        }

        // Single connection close treats 204 and 404 (already closed) as accepted,
        // while close-all accepts 204, rejects 404, and both reject 500 or transport error.
        assertTrue(Clash.isCloseConnectionResponseAccepted("", LocalApiResponse(204, "", null)))
        assertTrue(Clash.isCloseConnectionResponseAccepted("conn-1", LocalApiResponse(204, "", null)))
        assertTrue(Clash.isCloseConnectionResponseAccepted("conn-1", LocalApiResponse(404, """{"message":"not found"}""", null)))
        assertFalse(Clash.isCloseConnectionResponseAccepted("", LocalApiResponse(404, "", null)))
        assertFalse(Clash.isCloseConnectionResponseAccepted("conn-1", LocalApiResponse(500, "", null)))
        assertFalse(Clash.isCloseConnectionResponseAccepted("conn-1", LocalApiResponse(204, "", "timeout")))

        // Malformed JSON payloads throw ClashException rather than raw serialization errors.
        try {
            Clash.decodeConnectionsSnapshot("{broken")
            fail("expected ClashException on invalid connections JSON")
        } catch (_: ClashException) {
        }
        try {
            Clash.decodeRules("{broken")
            fail("expected ClashException on invalid rules JSON")
        } catch (_: ClashException) {
        }
    }

    @Test
    fun parseRfc3339HandlesTimezonesFractionsAndLeapYears() {
        assertEquals(0L, Clash.parseRfc3339ToEpochMillis("1970-01-01T00:00:00Z"))

        val utc = Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00Z")
        val plus8 = Clash.parseRfc3339ToEpochMillis("2027-01-01T13:30:00+08:00")
        val minus5 = Clash.parseRfc3339ToEpochMillis("2027-01-01T00:30:00-05:00")
        assertTrue(utc > 0L)
        assertEquals(utc, plus8)
        assertEquals(utc, minus5)

        assertEquals(utc + 500L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.5Z"))
        assertEquals(utc + 50L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.05Z"))
        assertEquals(utc + 5L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.005Z"))
        assertEquals(utc + 123L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.123Z"))
        assertEquals(utc + 123L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.123987654Z"))

        // Pre-1970 epoch timestamps
        assertEquals(-1_000L, Clash.parseRfc3339ToEpochMillis("1969-12-31T23:59:59Z"))
        assertEquals(-500L, Clash.parseRfc3339ToEpochMillis("1969-12-31T23:59:59.500Z"))
        assertEquals(-86_400_000L, Clash.parseRfc3339ToEpochMillis("1969-12-31T00:00:00Z"))

        val leap = Clash.parseRfc3339ToEpochMillis("2024-02-29T23:59:59.999Z")
        val nextDay = Clash.parseRfc3339ToEpochMillis("2024-03-01T00:00:00Z")
        assertEquals(nextDay - 1L, leap)

        // Lowercase 't'/'z', leap second :60, and century leap year 2000
        assertEquals(utc, Clash.parseRfc3339ToEpochMillis("2027-01-01t05:30:00z"))
        assertEquals(utc + 60_000L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:60Z"))
        assertTrue(Clash.parseRfc3339ToEpochMillis("2000-02-29T00:00:00Z") > 0L)

        // Malformed timestamps rejected: missing TZ, trailing garbage, out-of-range TZ,
        // signs in digit fields, bare '.', and impossible calendar dates.
        val invalidTimestamps = listOf(
            "",
            "invalid",
            "2027-13-40T99:99:99Z",
            "2027-01-01T00:00:00",
            "2027-01-01T00:00:00.5",
            "2027-01-01T00:00:00Zfoo",
            "2027-01-01T00:00:00+08:00extra",
            "2027-01-01T00:00:00+99:99",
            "2027-01-01T00:00:00+24:00",
            "2027-01-01T00:00:00-00:60",
            "-001-01-01T00:00:00Z",
            "2027-+1-01T00:00:00Z",
            "2027-01-01T00:00:00+-1:+5",
            "2027-01-01T00:00:00.Z",
            "2027-01-01T00:00:00.+08:00",
            "2025-02-29T00:00:00Z",
            "2100-02-29T00:00:00Z",
            "2027-04-31T00:00:00Z",
            "2027-02-30T00:00:00Z",
        )
        for (ts in invalidTimestamps) {
            assertEquals("expected 0L for malformed RFC3339 '$ts'", 0L, Clash.parseRfc3339ToEpochMillis(ts))
        }
    }

    @Test
    fun decodeConnectionsSnapshotParsesAndSortsDeterministically() {
        val json = """
            {
              "downloadTotal": 123456,
              "uploadTotal": 654321,
              "memory": 0,
              "connections": [
                {
                  "id": "older-id",
                  "metadata": {
                    "network": "tcp",
                    "type": "Socks5",
                    "host": "example.com",
                    "destinationIP": "93.184.216.34",
                    "destinationPort": "443",
                    "sourceIP": "127.0.0.1",
                    "sourcePort": 54321,
                    "process": "com.example.app"
                  },
                  "upload": 100,
                  "download": 200,
                  "start": "2027-01-01T05:00:00.100Z",
                  "chains": ["Proxy", "NodeA"],
                  "rule": "DomainSuffix",
                  "rulePayload": "example.com"
                },
                {
                  "id": "newer-id",
                  "metadata": {
                    "network": "udp",
                    "type": "Inner",
                    "host": "",
                    "destinationIP": "1.1.1.1",
                    "destinationPort": 53,
                    "sourceIP": "172.19.0.1",
                    "sourcePort": "40000"
                  },
                  "upload": 50,
                  "download": 80,
                  "start": "2027-01-01T05:01:00.000Z",
                  "chains": ["DIRECT"],
                  "rule": "Match",
                  "rulePayload": ""
                },
                null
              ]
            }
        """.trimIndent()

        val snap = Clash.decodeConnectionsSnapshot(json, fallbackMemory = 98_765_432L)
        assertEquals(123456L, snap.downloadTotal)
        assertEquals(654321L, snap.uploadTotal)
        assertEquals(98_765_432L, snap.memory)
        assertEquals(2, snap.connections.size)

        // Newer connection sorted first
        assertEquals("newer-id", snap.connections[0].id)
        assertEquals(53, snap.connections[0].destinationPort)
        assertEquals(40000, snap.connections[0].sourcePort)

        assertEquals("older-id", snap.connections[1].id)
        assertEquals(443, snap.connections[1].destinationPort)
        assertEquals(54321, snap.connections[1].sourcePort)
        assertEquals("example.com", snap.connections[1].host)
        assertEquals(listOf("Proxy", "NodeA"), snap.connections[1].chains)

        // raw.memory > 0 overrides fallbackMemory, same-start ties break by id,
        // and null metadata / non-numeric ports decode safely.
        val tieJson = """
            {
              "memory": 42000,
              "connections": [
                {"id": "b-id", "metadata": null, "start": "2027-01-01T05:00:00Z"},
                {"id": "a-id", "metadata": {"destinationPort": "abc"}, "start": "2027-01-01T05:00:00Z"}
              ]
            }
        """.trimIndent()
        val tieSnap = Clash.decodeConnectionsSnapshot(tieJson, fallbackMemory = 99_999L)
        assertEquals(42000L, tieSnap.memory)
        assertEquals(listOf("a-id", "b-id"), tieSnap.connections.map { it.id })
        assertEquals(0, tieSnap.connections[0].destinationPort)

        val nullConnSnap = Clash.decodeConnectionsSnapshot("""{"connections": null}""", fallbackMemory = 123L)
        assertEquals(123L, nullConnSnap.memory)
        assertTrue(nullConnSnap.connections.isEmpty())
    }

    @Test
    fun connectionItemDisplayHelpersHandleEdgeCases() {
        assertEquals("", ConnectionItem(host = "", destinationIP = "", destinationPort = 443).displayTarget)
        assertEquals("", ConnectionItem(host = "   ", destinationIP = "", destinationPort = 443).displayTarget)
        assertEquals("", ConnectionItem(host = "", destinationIP = "   ", destinationPort = 443).displayTarget)
        assertEquals("", ConnectionItem(host = "  ", destinationIP = "\t ", destinationPort = 443).displayTarget)
        assertEquals("example.com:443", ConnectionItem(host = " example.com ", destinationIP = "1.1.1.1", destinationPort = 443).displayTarget)
        assertEquals("1.1.1.1:53", ConnectionItem(host = "   ", destinationIP = " 1.1.1.1 ", destinationPort = 53).displayTarget)
        assertEquals("example.com", ConnectionItem(host = "example.com", destinationPort = 0).displayTarget)
        assertEquals("example.com", ConnectionItem(host = "example.com", destinationPort = -1).displayTarget)
        assertEquals("[2001:db8::1]:443", ConnectionItem(destinationIP = "2001:db8::1", destinationPort = 443).displayTarget)
        assertEquals("[2001:db8::1]:443", ConnectionItem(destinationIP = "[2001:db8::1]", destinationPort = 443).displayTarget)
        assertEquals("2001:db8::1", ConnectionItem(destinationIP = "2001:db8::1", destinationPort = 0).displayTarget)
        assertEquals("NodeA → Proxy", ConnectionItem(chains = listOf("Proxy", "NodeA")).displayChain)
        assertEquals("Match", ConnectionItem(rule = "Match", rulePayload = "").displayRule)
        assertEquals("DomainSuffix (example.com)", ConnectionItem(rule = "DomainSuffix", rulePayload = "example.com").displayRule)
    }

    @Test
    fun trafficFormattingAlwaysUsesAsciiDecimalPoint() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            val downBytes = 512L
            val upKiB = (1L shl 30) or 105L // 1.05 KiB
            val packedSmall = (upKiB shl 32) or downBytes
            assertEquals("512 Bytes", packedSmall.trafficDownload())
            assertEquals("1.05 KiB", packedSmall.trafficUpload())

            val downMiB = (2L shl 30) or 1234L // 12.34 MiB
            val upGiB = (3L shl 30) or 205L // 2.05 GiB
            val packedLarge = (upGiB shl 32) or downMiB
            assertEquals("12.34 MiB", packedLarge.trafficDownload())
            assertEquals("2.05 GiB", packedLarge.trafficUpload())
            assertTrue(packedLarge.trafficTotal().endsWith(" GiB"))
            assertTrue(packedLarge.trafficTotal().contains('.'))
            assertFalse(packedLarge.trafficTotal().contains(','))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun decodeRulesParsesExtraStatsAndDisabledFlag() {
        val json = """
            {
              "rules": [
                {
                  "index": 0,
                  "type": "DomainSuffix",
                  "payload": "github.com",
                  "proxy": "Proxy",
                  "size": -1,
                  "extra": {
                    "disabled": true,
                    "hitCount": 42,
                    "missCount": 100
                  }
                },
                {
                  "index": 1,
                  "type": "GeoIP",
                  "payload": "CN",
                  "proxy": "DIRECT",
                  "size": 8192
                }
              ]
            }
        """.trimIndent()

        val rules = Clash.decodeRules(json)
        assertEquals(2, rules.size)

        assertEquals(0, rules[0].index)
        assertEquals("DomainSuffix", rules[0].type)
        assertEquals("github.com", rules[0].payload)
        assertEquals("Proxy", rules[0].proxy)
        assertEquals(-1, rules[0].size)
        assertTrue(rules[0].disabled)
        assertEquals(42L, rules[0].hitCount)
        assertEquals(100L, rules[0].missCount)

        assertEquals(1, rules[1].index)
        assertEquals(8192, rules[1].size)
        assertFalse(rules[1].disabled)
        assertEquals(0L, rules[1].hitCount)
        assertEquals(0L, rules[1].missCount)

        // Omitted and negative indices fall back to positional index; null entries/lists handled safely.
        val fallbackJson = """
            {
              "rules": [
                {"type": "Domain", "payload": "a.com", "proxy": "DIRECT"},
                null,
                {"index": -5, "type": "Match", "payload": "", "proxy": "Proxy"}
              ]
            }
        """.trimIndent()
        val fallbackRules = Clash.decodeRules(fallbackJson)
        assertEquals(2, fallbackRules.size)
        assertEquals(0, fallbackRules[0].index)
        assertEquals(2, fallbackRules[1].index)

        assertTrue(Clash.decodeRules("""{"rules": null}""").isEmpty())
    }
}
