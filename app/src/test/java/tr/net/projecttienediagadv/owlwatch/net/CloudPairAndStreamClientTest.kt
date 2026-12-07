package tr.net.projecttienediagadv.owlwatch.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient.RemoteCommand

class CloudPairAndStreamClientTest {

    @Test
    fun `validatePairCode accepts 6-digit numeric codes and rejects invalid inputs`() {
        assertEquals("482910", CloudPairAndStreamClient.validatePairCode("482910"))
        assertEquals("482910", CloudPairAndStreamClient.validatePairCode("482 910"))

        val invalid = listOf("", "12345", "1234567", "12A456", "abcdef")
        for (bad in invalid) {
            try {
                CloudPairAndStreamClient.validatePairCode(bad)
                fail("Geçersiz eşleştirme kodu reddedilmeliydi: '$bad'")
            } catch (_: IllegalArgumentException) {
                // Beklenen
            }
        }
    }

    @Test
    fun `requireAllowedHttpsUrl enforces HTTPS and TieneDiaga host allowlist`() {
        val prod = CloudPairAndStreamClient.requireAllowedHttpsUrl("https://projecttienediagadv.net.tr/api/owlwatch/pair/claim")
        assertEquals("projecttienediagadv.net.tr", prod.host)

        val staging = CloudPairAndStreamClient.requireAllowedHttpsUrl("https://oracle-staging.projecttienediagadv.net.tr/api/owlwatch/stream/frame")
        assertEquals("oracle-staging.projecttienediagadv.net.tr", staging.host)

        val blocked = listOf(
            "http://projecttienediagadv.net.tr/api/owlwatch/pair/claim",
            "https://evil.example.com/api/owlwatch/pair/claim",
            "file:///tmp/frame.jpg",
            ""
        )
        for (bad in blocked) {
            try {
                CloudPairAndStreamClient.requireAllowedHttpsUrl(bad)
                fail("Güvensiz veya izinli olmayan URL reddedilmeliydi: '$bad'")
            } catch (_: SecurityException) {
                // Beklenen
            }
        }
    }

    @Test
    fun `parsePairClaimResponse extracts device credentials and rejects incomplete JSON`() {
        val json = """{"deviceId":"dev_abcdef1234567890","deviceName":"Xiaomi Note 8","token":"owd_secretToken1234567890"}"""
        val result = CloudPairAndStreamClient.parsePairClaimResponse(json)
        assertEquals("dev_abcdef1234567890", result.deviceId)
        assertEquals("Xiaomi Note 8", result.deviceName)
        assertEquals("owd_secretToken1234567890", result.token)

        try {
            CloudPairAndStreamClient.parsePairClaimResponse("""{"deviceId":"dev_123"}""")
            fail("Eksik token alanı reddedilmeliydi")
        } catch (_: IllegalArgumentException) {
            // Beklenen
        }
    }

    @Test
    fun `parseFramePushResponse parses flash disconnect and quality piggyback commands`() {
        val json = """
            {
              "ok": true,
              "seq": 42,
              "commands": [
                {"type": "flash", "enabled": true, "ts": 1700000001},
                {"type": "quality", "preset": "fhd", "ts": 1700000002},
                {"type": "quality", "preset": "4k_invalid", "ts": 1700000003},
                {"type": "unknown_cmd", "foo": "bar"},
                {"type": "disconnect", "ts": 1700000004}
              ]
            }
        """.trimIndent()

        val result = CloudPairAndStreamClient.parseFramePushResponse(json, rttMs = 85L)
        assertEquals(42L, result.seq)
        assertEquals(85L, result.rttMs)
        assertEquals(3, result.commands.size)
        assertEquals(RemoteCommand.FlashCommand(true), result.commands[0])
        assertEquals(RemoteCommand.QualityCommand("fhd"), result.commands[1])
        assertTrue(result.commands[2] is RemoteCommand.DisconnectCommand)
    }

    @Test
    fun `buildAuthHeaders sets both proxy-safe X-Owl-Token and Authorization Bearer headers`() {
        val headers = CloudPairAndStreamClient.buildAuthHeaders("  owd_sampleToken123456  ")
        assertEquals("owd_sampleToken123456", headers[CloudPairAndStreamClient.HEADER_OWL_TOKEN])
        assertEquals("Bearer owd_sampleToken123456", headers[CloudPairAndStreamClient.HEADER_AUTHORIZATION])
    }
}
