package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.KeyAgreement

/*
 * In-person pairing. Each phone shows a QR code with its P-256 public key, phone number and name,
 * and scans the other's. Both then compute the same ECDH secret, so nothing secret is ever in a QR
 * code. Keys are derived HKDF-style from that secret:
 *   prk         = HMAC(salt = SHA-256(both full QR texts, sorted, "\n"-joined), ecdhSecret)
 *                 the QR texts include phone and name, so swapping either changes every key and the code
 *   message key = HMAC(prk, "SC2 enc " + SHA-256(senderPublicKey) + 0x01), AES-256-GCM, one key per
 *                 direction, so a phone never accepts its own message reflected back as if from the partner
 *   confirm code= 6 digits from HMAC(prk, "SC1 confirm" + 0x01); the user must confirm both phones match
 */

/** What a phone shows in its QR code. Nothing in it is secret. */
class PairCode(val publicKey: ByteArray, val phone: String, val name: String) {
    fun encode() = "SCP1|${b64(publicKey)}|$phone|$name"

    companion object {
        val PHONE = Regex("\\+?[0-9]{6,15}")

        fun parse(s: String): PairCode? {
            val p = s.split('|', limit = 4)
            if (p.size != 4 || p[0] != "SCP1") return null
            if (!PHONE.matches(p[2])) return null
            val name = p[3]
            if (name.isBlank() || name.length > 40 || name.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) return null // no zero-width tricks
            val key = runCatching { b64d(p[1]).also { publicKeyFrom(it) } }.getOrNull() ?: return null
            return PairCode(key, p[2], name)
        }
    }
}

class Paired(val prk: ByteArray, val myPub: ByteArray, val partnerPub: ByteArray) {
    val sendKey get() = messageKey(myPub)
    val recvKey get() = messageKey(partnerPub)
    val confirmCode: String
        get() {
            val n = (ByteBuffer.wrap(expand("SC1 confirm".toByteArray())).int.toLong() and 0xFFFFFFFFL) % 1_000_000
            val s = String.format(Locale.ROOT, "%06d", n)
            return s.take(3) + " " + s.drop(3)
        }

    private fun messageKey(senderPub: ByteArray) = expand("SC2 enc ".toByteArray() + sha256(senderPub))
    private fun expand(info: ByteArray) = hmac(prk, info, byteArrayOf(1))
}

fun newKeyPair(): KeyPair =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

/** Decodes a public key and checks the point really is on its curve (blocks invalid-curve tricks). */
fun publicKeyFrom(bytes: ByteArray): ECPublicKey {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes)) as ECPublicKey
    val curve = key.params.curve
    val p = (curve.field as ECFieldFp).p
    val x = key.w.affineX
    val y = key.w.affineY
    require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p)
    require(y.modPow(BigInteger.valueOf(2), p) == (x.pow(3) + curve.a * x + curve.b).mod(p))
    return key
}

fun pair(myPrivate: PrivateKey, mine: PairCode, theirs: PairCode): Paired {
    val myPub = mine.publicKey
    val partnerPub = theirs.publicKey
    require(!myPub.contentEquals(partnerPub)) { "own key" }
    val partner = publicKeyFrom(partnerPub)
    val myParams = (myPrivate as ECPrivateKey).params
    require(partner.params.curve == myParams.curve && partner.params.generator == myParams.generator) { "wrong curve" }
    val z = KeyAgreement.getInstance("ECDH").run {
        init(myPrivate)
        doPhase(partner, true)
        generateSecret()
    }
    // Names can't contain control characters, so "\n" can't be faked inside either text.
    val salt = sha256(listOf(mine.encode(), theirs.encode()).sorted().joinToString("\n").toByteArray())
    return Paired(hmac(salt, z), myPub, partnerPub)
}

/** Pairing state of one person (see [PersonPrefs]). The private key is kept only until this phone has scanned that person. */
object Pairing {
    /** This phone's QR content. The same text must be used for display and for pairing, since it feeds the keys. */
    fun ownCode(prefs: SharedPreferences, phone: String, name: String) = PairCode(ownPublicKey(prefs), phone, name)

    fun ownPublicKey(prefs: SharedPreferences): ByteArray {
        prefs.getString("myPub", null)?.let { return b64d(it) }
        val kp = newKeyPair()
        prefs.edit {
            putString("myPub", b64(kp.public.encoded))
            putString("pairPriv", b64(kp.private.encoded))
        }
        return kp.public.encoded
    }

    /** Returns null on success, or a friendly error to show. */
    fun complete(prefs: SharedPreferences, mine: PairCode, scanned: String): Txt? {
        val code = PairCode.parse(scanned) ?: return txt(R.string.pair_not_a_code)
        if (code.publicKey.contentEquals(mine.publicKey)) return txt(R.string.pair_own_code)
        val priv = prefs.getString("pairPriv", null) ?: return txt(R.string.pair_start_over)
        val paired = runCatching {
            pair(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b64d(priv))), mine, code)
        }.getOrElse { return txt(R.string.pair_failed) }
        prefs.edit {
            putString("prk", b64(paired.prk))
            putString("partnerPub", b64(code.publicKey))
            putString("partnerName", code.name)
            putString("partnerPhone", code.phone)
            remove("pairPriv")
        }
        return null
    }

    fun load(prefs: SharedPreferences): Paired? {
        val prk = prefs.getString("prk", null) ?: return null
        val partner = prefs.getString("partnerPub", null) ?: return null
        return Paired(b64d(prk), ownPublicKey(prefs), b64d(partner))
    }

    /**
     * Set only after the user has compared the codes on both phones. Nothing may trust a person before this.
     * For one person's view: that person. For the main prefs: anyone (the phone has someone to share with).
     */
    fun isConfirmed(prefs: SharedPreferences): Boolean =
        if (prefs is PersonPrefs) prefs.getBoolean("pairConfirmed", false) && load(prefs) != null else People.of(prefs).any { isConfirmed(it) }

    fun confirm(prefs: SharedPreferences) = prefs.edit { putBoolean("pairConfirmed", true) }
}
