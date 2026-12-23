package app.safecircle

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Small helpers shared by Pins, Pairing and Messages. java.util.Base64 (not android.util) so unit tests run on the JVM.

internal fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

internal fun b64d(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

internal fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

internal fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        data.forEach { update(it) }
        doFinal()
    }

internal fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }
