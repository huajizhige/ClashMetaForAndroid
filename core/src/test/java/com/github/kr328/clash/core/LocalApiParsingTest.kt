package com.github.kr328.clash.core

import com.github.kr328.clash.core.bridge.ClashException
import com.github.kr328.clash.core.bridge.LocalApiResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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

        // Single connection close treats 204 and 404 (already closed) as accepted,
        // while close-all rejects 404 and both reject 500 or transport error.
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
        assertEquals(utc + 123L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.123Z"))
        assertEquals(utc + 123L, Clash.parseRfc3339ToEpochMillis("2027-01-01T05:30:00.123987654Z"))

        val leap = Clash.parseRfc3339ToEpochMillis("2024-02-29T23:59:59.999Z")
        val nextDay = Clash.parseRfc3339ToEpochMillis("2024-03-01T00:00:00Z")
        assertEquals(nextDay - 1L, leap)

        assertEquals(0L, Clash.parseRfc3339ToEpochMillis(""))
        assertEquals(0L, Clash.parseRfc3339ToEpochMillis("invalid"))
        assertEquals(0L, Clash.parseRfc3339ToEpochMillis("2027-13-40T99:99:99Z"))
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
    }
}
