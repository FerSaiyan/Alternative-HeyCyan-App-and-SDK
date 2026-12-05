package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature

/**
 * End-to-end chain test on the JVM: a stand-in signing server (a locally generated RSA-2048 keypair)
 * signs the exact message the firmware rebuilds; we build the BLE mode-2 frame from the signature,
 * then act as the firmware would — parse the frame, rebuild the message from the window, and RSA-verify
 * against the matching public key.
 *
 * This proves the whole token -> frame -> verify chain is byte-correct (message layout, little-endian
 * windows, 256-byte signature placement, PKCS#1 v1.5 / SHA-256) independently of the vendor's real key.
 * The only thing it cannot exercise is the vendor's actual signing key, which only the vendor holds.
 */
class HeyCyanServerAuthVerifyRoundTripTest {

    private val mac = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
    private val start = 1_700_000_000L
    private val end = start + 172_800L

    private fun genKeyPair() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    /**
     * Stand-in for HeyCyan's signing server: signs "GSAT"+mac+start+end with its private key, over the
     * device-epoch window (the exact bytes the frame carries and the firmware rebuilds).
     */
    private fun serverSign(privateKey: java.security.PrivateKey): ByteArray {
        val msg = HeyCyanServerAuthFrames.signedMessage(
            mac, HeyCyanServerAuthFrames.toDeviceEpoch(start), HeyCyanServerAuthFrames.toDeviceEpoch(end),
        )
        return Signature.getInstance("SHA256withRSA").run {
            initSign(privateKey)
            update(msg)
            sign()
        }
    }

    /** Stand-in for the firmware verify: rebuild the message from the frame's window, verify the sig. */
    private fun firmwareVerify(frame: ByteArray, publicKey: java.security.PublicKey, ownMac: ByteArray): Boolean {
        val parsed = com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol.parseBcFrame(frame)
            ?: return false // bad CRC or malformed
        if (parsed.opcode != HeyCyanServerAuthFrames.CMD_DEVICE_AUTH) return false
        val inner = parsed.payload
        if ((inner[1].toInt() and 0xFF) != HeyCyanServerAuthFrames.MODE_WRITE_TICKET) return false
        val fwStart = HeyCyanServerAuthFrames.readLe32(inner, 4)
        val fwEnd = HeyCyanServerAuthFrames.readLe32(inner, 8)
        val sig = inner.copyOfRange(12, 12 + HeyCyanServerAuthFrames.SIGNATURE_LEN)
        val rebuilt = HeyCyanServerAuthFrames.signedMessage(ownMac, fwStart, fwEnd)
        return Signature.getInstance("SHA256withRSA").run {
            initVerify(publicKey)
            update(rebuilt)
            verify(sig)
        }
    }

    @Test
    fun validServerSignatureIsAcceptedByTheFirmwareVerify() {
        val kp = genKeyPair()
        val sig = serverSign(kp.private)
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(start, end, sig)
        assertTrue("firmware verify must accept a genuine server signature",
            firmwareVerify(frame, kp.public, mac))
    }

    @Test
    fun signatureFromAnotherKeyIsRejected() {
        val serverKp = genKeyPair()
        val attackerKp = genKeyPair()
        val sig = serverSign(attackerKp.private) // signed by the wrong key
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(start, end, sig)
        assertFalse("a signature not from the server key must fail",
            firmwareVerify(frame, serverKp.public, mac))
    }

    @Test
    fun wrongMacIsRejected() {
        val kp = genKeyPair()
        val sig = serverSign(kp.private)
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(start, end, sig)
        val otherMac = byteArrayOf(0, 0, 0, 0, 0, 1)
        assertFalse("a ticket for a different MAC must fail", firmwareVerify(frame, kp.public, otherMac))
    }

    @Test
    fun tamperedWindowIsRejected() {
        val kp = genKeyPair()
        val sig = serverSign(kp.private)
        // Present a different window than the server signed.
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(start, end + 1, sig)
        assertFalse("tampering with the validity window must fail", firmwareVerify(frame, kp.public, mac))
    }
}
