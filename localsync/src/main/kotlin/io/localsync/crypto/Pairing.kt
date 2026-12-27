package io.localsync.crypto

/**
 *
 *                                          <-  {idB, pubB, nB}
 *
 */
object Pairing {
    const val NONCE = 16

    fun commit(pub: ByteArray, nonce: ByteArray): String = Bytes.b64(Bytes.sha256(Bytes.utf8("lspair-c|"), pub, nonce))

    fun code(pubA: ByteArray, pubB: ByteArray, nA: ByteArray, nB: ByteArray): String {
        val h = Bytes.sha256(Bytes.utf8("lspair-sas|"), pubA, pubB, nA, nB)
        val v = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
                ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        return "%06d".format(v % 1_000_000)
    }
}

data class PairStartReq(val deviceId: String = "", val name: String = "", val commit: String = "")
data class PairStartResp(val deviceId: String = "", val name: String = "", val pub: String = "", val nonce: String = "")
data class PairRevealReq(val deviceId: String = "", val pub: String = "", val nonce: String = "")
data class PairRevealResp(val ok: Boolean = false)

data class PendingPairing(
    val peerId: String,
    val peerName: String,
    val peerPub: ByteArray,
    val code: String,
    val fingerprint: String = DeviceIdentity.fingerprintOf(peerPub),
    val previousFingerprint: String? = null
) {
    val keyChanged: Boolean get() = previousFingerprint != null
}

class KeyChangedException(val peerId: String, val oldFingerprint: String, val newFingerprint: String) :
    Exception("identity key of $peerId changed: #${oldFingerprint.take(8)} -> #${newFingerprint.take(8)}")

data class PairingResult(val matched: Boolean, val oldFingerprint: String?)
