package tr.net.projecttienediagadv.owlwatch.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.media.QualityPreset
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.FrameHeader
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.FrameType
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.PacketFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class SessionCryptoTest {

    @Test
    fun `generatePairingPin produces 6-digit numeric PIN and verifies constant-time`() {
        val pin = SessionCrypto.generatePairingPin()
        assertEquals(6, pin.length)
        assertTrue(SessionCrypto.isValidPinFormat(pin))
        assertTrue(SessionCrypto.verifyPairingPin(pin, pin))
        assertFalse(SessionCrypto.verifyPairingPin(pin, "00000A"))
        assertFalse(SessionCrypto.verifyPairingPin("123456", "123457"))
    }

    @Test
    fun `ECDH P-256 + HKDF-SHA256 derives bidirectional AES-128-GCM session ciphers`() {
        val broadcasterKp = SessionCrypto.generateEphemeralKeyPair()
        val viewerKp = SessionCrypto.generateEphemeralKeyPair()
        val pin = SessionCrypto.generatePairingPin()

        val broadcasterPeerKey = SessionCrypto.decodePeerPublicKey(viewerKp.public.encoded)
        val viewerPeerKey = SessionCrypto.decodePeerPublicKey(broadcasterKp.public.encoded)

        val broadcasterCipher = SessionCrypto.deriveSessionCipher(
            localKeyPair = broadcasterKp,
            peerPublicKey = broadcasterPeerKey,
            pairingPin = pin,
            role = SessionCrypto.EndpointRole.BROADCASTER
        )
        val viewerCipher = SessionCrypto.deriveSessionCipher(
            localKeyPair = viewerKp,
            peerPublicKey = viewerPeerKey,
            pairingPin = pin,
            role = SessionCrypto.EndpointRole.VIEWER
        )

        broadcasterCipher.use { b ->
            viewerCipher.use { v ->
                val videoPayload = "keyframe-h265-data".toByteArray(Charsets.UTF_8)
                val aad = "header-aad".toByteArray(Charsets.UTF_8)

                val encryptedFromBroadcaster = b.encrypt(videoPayload, aad)
                val decryptedByViewer = v.decrypt(encryptedFromBroadcaster, aad)
                assertArrayEquals(videoPayload, decryptedByViewer)

                val controlPayload = ControlCommand.encode(ControlCommand.SetTorch(true))
                val encryptedFromViewer = v.encrypt(controlPayload)
                val decryptedByBroadcaster = b.decrypt(encryptedFromViewer)
                assertArrayEquals(controlPayload, decryptedByBroadcaster)
            }
        }
    }

    @Test
    fun `corrupted GCM authentication tag or tampered AAD is rejected`() {
        val kp1 = SessionCrypto.generateEphemeralKeyPair()
        val kp2 = SessionCrypto.generateEphemeralKeyPair()
        val pin = "482910"

        val tx = SessionCrypto.deriveSessionCipher(kp1, kp2.public, pin, SessionCrypto.EndpointRole.BROADCASTER)
        val rx = SessionCrypto.deriveSessionCipher(kp2, kp1.public, pin, SessionCrypto.EndpointRole.VIEWER)

        tx.use { sender ->
            rx.use { receiver ->
                val aad = byteArrayOf(1, 2, 3, 4)
                val packet = sender.encrypt("secret-frame".toByteArray(), aad)

                // Kimlik doğrulama etiketinin son baytını boz
                val corruptedTag = packet.copyOf()
                corruptedTag[corruptedTag.lastIndex] = (corruptedTag[corruptedTag.lastIndex].toInt() xor 0xFF).toByte()
                try {
                    receiver.decrypt(corruptedTag, aad)
                    fail("Bozuk GCM etiketi reddedilmeliydi")
                } catch (_: SecurityException) {
                    // Beklenen
                }

                // Farklı AAD ile çözme reddedilmeli
                try {
                    receiver.decrypt(packet, byteArrayOf(1, 2, 3, 9))
                    fail("Değiştirilmiş AAD reddedilmeliydi")
                } catch (_: SecurityException) {
                    // Beklenen
                }

                // Bozuk denemeler replay penceresini kirletmemiş olmalı; geçerli paket hâlâ çözülebilmeli
                assertArrayEquals("secret-frame".toByteArray(), receiver.decrypt(packet, aad))
            }
        }
    }

    @Test
    fun `replay attack and out-of-window packets are rejected`() {
        val kp1 = SessionCrypto.generateEphemeralKeyPair()
        val kp2 = SessionCrypto.generateEphemeralKeyPair()
        val pin = "910283"

        val tx = SessionCrypto.deriveSessionCipher(kp1, kp2.public, pin, SessionCrypto.EndpointRole.BROADCASTER)
        val rx = SessionCrypto.deriveSessionCipher(kp2, kp1.public, pin, SessionCrypto.EndpointRole.VIEWER)

        tx.use { sender ->
            rx.use { receiver ->
                val p0 = sender.encrypt("pkt-0".toByteArray())
                assertArrayEquals("pkt-0".toByteArray(), receiver.decrypt(p0))

                // Aynı paketin tekrar gönderimi (replay) reddedilmeli
                try {
                    receiver.decrypt(p0)
                    fail("Tekrarlanan paket reddedilmeliydi")
                } catch (_: SecurityException) {
                    // Beklenen
                }

                // 70 paket ileri atla -> pencere (64) dışındaki eski p1 reddedilmeli
                val p1 = sender.encrypt("pkt-1".toByteArray())
                var latest = ByteArray(0)
                repeat(70) { idx ->
                    latest = sender.encrypt("pkt-${idx + 2}".toByteArray())
                }
                receiver.decrypt(latest)

                try {
                    receiver.decrypt(p1)
                    fail("64 paketlik replay penceresi dışındaki eski paket reddedilmeliydi")
                } catch (_: SecurityException) {
                    // Beklenen
                }
            }
        }
    }

    @Test
    fun `PacketFrameCodec enforces 16-byte header, ControlCommand roundtrip and DoS max size rejection`() {
        val cmd = ControlCommand.BatteryTelemetryPayload(
            percent = 74,
            isCharging = true,
            tempC = 38.5f,
            thermalLevel = ThermalLevel.MODERATE
        )
        val cmdBytes = ControlCommand.encode(cmd)
        assertEquals(cmd, ControlCommand.decode(cmdBytes))

        val switchCmd = ControlCommand.SwitchQuality(QualityPreset.BLUETOOTH_HD)
        assertEquals(switchCmd, ControlCommand.decode(ControlCommand.encode(switchCmd)))

        val frame = PacketFrame(
            header = FrameHeader(
                frameType = FrameType.TELEMETRY,
                flags = PacketFrameCodec.FLAG_PRIORITY,
                seq = 42,
                timestampUs = 123_456_789L,
                payloadLength = cmdBytes.size
            ),
            payload = cmdBytes
        )

        val baos = ByteArrayOutputStream()
        PacketFrameCodec.writeFrame(baos, frame)
        val wire = baos.toByteArray()
        assertEquals(PacketFrameCodec.HEADER_BYTES + cmdBytes.size, wire.size)

        val decoded = PacketFrameCodec.readFrame(ByteArrayInputStream(wire))
        assertEquals(frame, decoded)

        // Aşırı boyutlu (DoS/OOM) payloadLength içeren sahte 16 baytlık başlık reddedilmeli
        val maliciousHeader = ByteArray(PacketFrameCodec.HEADER_BYTES)
        maliciousHeader[0] = 0x4F // 'O'
        maliciousHeader[1] = 0x57 // 'W'
        maliciousHeader[2] = ((1 shl 4) or FrameType.VIDEO.code).toByte()
        maliciousHeader[3] = 0
        // payloadLength = 0x500000 (~5 MiB > 2 MiB sınırı)
        maliciousHeader[13] = 0x50
        maliciousHeader[14] = 0x00
        maliciousHeader[15] = 0x00

        try {
            PacketFrameCodec.readFrame(ByteArrayInputStream(maliciousHeader))
            fail("Maks boyut sınırını aşan çerçeve reddedilmeliydi")
        } catch (_: SecurityException) {
            // Beklenen DoS/OOM koruması
        }
    }
}
