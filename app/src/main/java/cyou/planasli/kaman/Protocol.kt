package cyou.planasli.kaman

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Kaman/1 client protocol core. Byte-for-byte compatible with the Go
 * server in ../kaman (see docs/PROTOCOL-fa.md there):
 * X25519 + HKDF-SHA256 + ChaCha20-Poly1305, randomised handshake and
 * padding sizes, replay window, no magic bytes.
 */
object Protocol {
    const val PKT_DATA: Byte = 0x01
    const val PKT_KEEPALIVE: Byte = 0x02
    const val PKT_CLOSE: Byte = 0x03
    const val SESSION_ID_LEN = 8
    const val HEADER_LEN = SESSION_ID_LEN + 8

    private val random = SecureRandom()

    private fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(publicKey, 0), out, 0)
        require(out.any { it != 0.toByte() }) { "invalid shared secret" }
        return out
    }

    private fun derive(secret: ByteArray, salt: ByteArray, info: String, length: Int): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(secret, salt, "kaman/1 $info".toByteArray(Charsets.UTF_8)))
        val out = ByteArray(length)
        hkdf.generateBytes(out, 0, length)
        return out
    }

    private fun aeadSeal(key: ByteArray, nonce: ByteArray, ad: ByteArray, plain: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, ad))
        val out = ByteArray(cipher.getOutputSize(plain.size))
        var len = cipher.processBytes(plain, 0, plain.size, out, 0)
        len += cipher.doFinal(out, len)
        return out.copyOf(len)
    }

    private fun aeadOpen(key: ByteArray, nonce: ByteArray, ad: ByteArray, cipherText: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, ad))
        val out = ByteArray(cipher.getOutputSize(cipherText.size))
        var len = cipher.processBytes(cipherText, 0, cipherText.size, out, 0)
        len += cipher.doFinal(out, len)
        return out.copyOf(len)
    }

    class PendingHandshake internal constructor(
        internal val secret: ByteArray,
        internal val saltBase: ByteArray
    )

    /** Builds msg1; total length is randomised (no fixed fingerprint). */
    fun buildMsg1(clientPrivate: ByteArray, serverPublic: ByteArray): Pair<ByteArray, PendingHandshake> {
        val ephemeral = X25519PrivateKeyParameters(random)
        val ePub = ephemeral.generatePublicKey().encoded
        val dh1 = dh(ephemeral.encoded, serverPublic)
        val dh2 = dh(clientPrivate, serverPublic)
        val clientPublic = X25519PrivateKeyParameters(clientPrivate, 0).generatePublicKey().encoded
        val k1 = derive(dh1, ePub, "msg1", 32)
        val padLen = 16 + (random.nextInt(180))
        val plain = ByteBuffer.allocate(32 + 8 + padLen)
            .put(clientPublic)
            .putLong(System.currentTimeMillis() / 1000)
            .put(ByteArray(padLen).also { random.nextBytes(it) })
            .array()
        val sealed = aeadSeal(k1, ByteArray(12), ePub, plain)
        return (ePub + sealed) to PendingHandshake(dh1 + dh2, ePub)
    }

    /** Verifies msg2 and returns the session plus assigned tunnel IP. */
    fun finishMsg2(msg: ByteArray, pending: PendingHandshake): Pair<Session, String> {
        require(msg.size in (SESSION_ID_LEN + 16 + 12)..2048) { "bad msg2 size" }
        val sessionId = msg.copyOfRange(0, SESSION_ID_LEN)
        val salt = pending.saltBase + sessionId
        val k2 = derive(pending.secret, salt, "msg2", 32)
        val plain = aeadOpen(k2, ByteArray(12), salt, msg.copyOfRange(SESSION_ID_LEN, msg.size))
        require(plain.size >= 12) { "short msg2" }
        val ip = "${plain[0].toInt() and 0xff}.${plain[1].toInt() and 0xff}." +
            "${plain[2].toInt() and 0xff}.${plain[3].toInt() and 0xff}"
        val session = Session(sessionId, pending.secret, salt)
        pending.secret.fill(0)
        return session to ip
    }

    internal fun sessionKeys(secret: ByteArray, salt: ByteArray): Triple<ByteArray, ByteArray, ByteArray> =
        Triple(
            derive(secret, salt, "data c2s", 32),
            derive(secret, salt, "data s2c", 32),
            derive(secret, salt, "pad", 32)
        )

    internal fun sealWith(key: ByteArray, counter: Long, header: ByteArray, plain: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
        return aeadSeal(key, nonce, header, plain)
    }

    internal fun openWith(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
        return aeadOpen(key, nonce, header, body)
    }

    internal fun padLength(profile: String, padKey: ByteArray, counter: Long): Int {
        if (profile == "off" || profile.isEmpty()) return 0
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(padKey)
        digest.update(ByteBuffer.allocate(8).putLong(counter).array())
        val sum = digest.digest()
        val v = ((sum[0].toInt() and 0xff) shl 8) or (sum[1].toInt() and 0xff)
        return when (profile) {
            "full" -> v % 513
            else -> if (v % 4 == 0) v % 129 else v % 33
        }
    }

    internal fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
}

class Session(
    val id: ByteArray,
    secret: ByteArray,
    salt: ByteArray
) {
    private val sendKey: ByteArray
    private val recvKey: ByteArray
    private val padKey: ByteArray
    private val sendCounter = AtomicLong(0)

    private var recvMax = 0L
    private val recvBits = LongArray(16) // 1024-packet replay window

    @Volatile
    var lastRxAt: Long = System.currentTimeMillis()
        private set

    init {
        val (c2s, s2c, pad) = Protocol.sessionKeys(secret, salt)
        sendKey = c2s
        recvKey = s2c
        padKey = pad
    }

    fun seal(type: Byte, payload: ByteArray, padProfile: String): ByteArray {
        val counter = sendCounter.incrementAndGet()
        val pad = Protocol.padLength(padProfile, padKey, counter)
        val plain = ByteBuffer.allocate(3 + payload.size + pad)
            .put(type)
            .putShort(payload.size.toShort())
            .put(payload)
            .put(Protocol.randomBytes(pad))
            .array()
        val header = ByteBuffer.allocate(Protocol.HEADER_LEN).put(id).putLong(counter).array()
        return header + Protocol.sealWith(sendKey, counter, header, plain)
    }

    /** Returns (type, payload) or throws on forgery/replay. */
    fun open(packet: ByteArray): Pair<Byte, ByteArray> {
        require(packet.size >= Protocol.HEADER_LEN + 16 + 3) { "short packet" }
        val header = packet.copyOfRange(0, Protocol.HEADER_LEN)
        val counter = ByteBuffer.wrap(packet, Protocol.SESSION_ID_LEN, 8).long
        val plain = Protocol.openWith(
            recvKey, counter, header,
            packet.copyOfRange(Protocol.HEADER_LEN, packet.size)
        )
        require(plain.size >= 3) { "short plaintext" }
        checkReplay(counter)
        val length = ByteBuffer.wrap(plain, 1, 2).short.toInt() and 0xffff
        require(3 + length <= plain.size) { "bad payload length" }
        lastRxAt = System.currentTimeMillis()
        return plain[0] to plain.copyOfRange(3, 3 + length)
    }

    @Synchronized
    private fun checkReplay(counter: Long) {
        require(counter > 0) { "replay" }
        if (counter > recvMax) {
            val shift = counter - recvMax
            if (shift >= 1024) {
                recvBits.fill(0)
            } else {
                val wordShift = (shift / 64).toInt()
                val bitShift = (shift % 64).toInt()
                val next = LongArray(16)
                for (i in 15 downTo 0) {
                    var v = 0L
                    if (i - wordShift >= 0) {
                        v = recvBits[i - wordShift] shl bitShift
                        if (bitShift > 0 && i - wordShift - 1 >= 0) {
                            v = v or (recvBits[i - wordShift - 1] ushr (64 - bitShift))
                        }
                    }
                    next[i] = v
                }
                next.copyInto(recvBits)
            }
            recvMax = counter
            recvBits[0] = recvBits[0] or 1L
            return
        }
        val diff = recvMax - counter
        require(diff < 1024) { "replay" }
        val word = (diff / 64).toInt()
        val bit = (diff % 64).toInt()
        require(recvBits[word] and (1L shl bit) == 0L) { "replay" }
        recvBits[word] = recvBits[word] or (1L shl bit)
    }
}
