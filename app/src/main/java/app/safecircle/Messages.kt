package app.safecircle

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted app-to-app message (by SMS and the internet relay). One single SMS, GSM-7 safe:
 *   SC2 <base64url(nonce[12] + AES-256-GCM(plaintext) + tag[16])>
 * plaintext = "<type> <id> <time> <body>", space-padded to a fixed 88 bytes, so every message has the same
 * length (a normal cancel and a duress cancel look identical) and the whole text is 159 characters.
 *   type  one letter A-Z (C = check-in)
 *   id    8 random base64url chars; the receiver drops ids it has already handled
 *   time  unix seconds when the event happened; queued messages keep their original time
 *   body  non-empty, single-spaced words of [A-Za-z0-9.,:;=+/_-]
 * Keys are per direction (see Pairing.kt), so a phone can't be fooled by its own message bounced back.
 * The carrier and anyone reading either phone's Messages app see only "SC2" and random-looking characters.
 */
class Message(val type: Char, val id: String, val time: Long, val body: String)

object Messages {
    const val PREFIX = "SC2 "
    const val SIZE = 116 // sealed bytes: nonce 12 + plaintext 88 + tag 16 (also what a hidden data SMS carries)
    const val PLAIN = 88
    const val TRAIL_PLAIN = 1024 // the internet-only trail (type Y): never an SMS, so it can be bigger
    private const val NONCE = 12
    private const val TAG_BITS = 128
    private const val MAX_AGE_S = 7 * 24 * 3600L
    private const val MAX_FUTURE_S = 10 * 60L
    private val AAD = "SC2".toByteArray()
    private val ID = Regex("[A-Za-z0-9_-]{8}")
    private val TIME = Regex("0|[1-9][0-9]{0,11}")
    val BODY = Regex("[A-Za-z0-9.,:;=+/_-]+( [A-Za-z0-9.,:;=+/_-]+)*")

    fun now() = System.currentTimeMillis() / 1000

    fun newId() = b64(randomBytes(6))

    /** [plain] = the padded size: [PLAIN] for everything that may go by SMS, [TRAIL_PLAIN] for the trail. */
    fun seal(key: ByteArray, type: Char, body: String, time: Long = now(), id: String = newId(), plain: Int = PLAIN): String {
        require(type in 'A'..'Z' && BODY.matches(body) && ID.matches(id) && time >= 0)
        val inner = "$type $id $time $body"
        require(inner.length <= plain) { "body too long" } // ASCII only, so chars == bytes
        val nonce = randomBytes(NONCE)
        val sealed = cipher(Cipher.ENCRYPT_MODE, key, nonce, plain).doFinal(inner.padEnd(plain, ' ').toByteArray(Charsets.US_ASCII))
        return PREFIX + b64(nonce + sealed)
    }

    /** Returns the message, or null if it isn't ours, was forged or tampered with, or is malformed. Check [inWindow] too. */
    fun open(key: ByteArray, wire: String, plain: Int = PLAIN): Message? {
        if (!wire.startsWith(PREFIX)) return null
        val payload = wire.substring(PREFIX.length)
        val raw = runCatching { b64d(payload) }.getOrNull() ?: return null
        if (raw.size != NONCE + plain + TAG_BITS / 8 || b64(raw) != payload) return null // one text, one spelling
        val inner = runCatching {
            cipher(Cipher.DECRYPT_MODE, key, raw.copyOf(NONCE), plain).doFinal(raw, NONCE, raw.size - NONCE)
        }.getOrNull() ?: return null
        val p = String(inner, Charsets.US_ASCII).trimEnd(' ').split(' ', limit = 4)
        if (p.size != 4 || p[0].length != 1 || p[0][0] !in 'A'..'Z') return null
        if (!ID.matches(p[1]) || !TIME.matches(p[2]) || !BODY.matches(p[3])) return null
        return Message(p[0][0], p[1], p[2].toLong(), p[3])
    }

    /** Rejects events more than 10 min in the future (clock skew) or older than 7 days. */
    fun inWindow(time: Long, now: Long = now()) = time in (now - MAX_AGE_S)..(now + MAX_FUTURE_S)

    // A trail can never be passed off as a text or the other way round: the size is part of what's authenticated.
    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, plain: Int) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        updateAAD(if (plain == PLAIN) AAD else "SC2/$plain".toByteArray())
    }
}
