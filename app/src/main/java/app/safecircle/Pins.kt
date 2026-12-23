package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

enum class PinResult { NORMAL, DURESS, WRONG, LOCKED }

/** Salted PBKDF2 hashes of the normal and duress PINs. The PINs themselves are never stored. */
class PinRecord(
    private val normalSalt: ByteArray,
    private val normalHash: ByteArray,
    private val duressSalt: ByteArray,
    private val duressHash: ByteArray,
) {
    fun check(input: String): PinResult {
        if (!Pins.isValid(input)) return PinResult.WRONG // whoever typed it already knows its length
        // Always compute both hashes, so how long a check takes never reveals which PIN matched.
        val normal = MessageDigest.isEqual(Pins.hash(input, normalSalt), normalHash)
        val duress = MessageDigest.isEqual(Pins.hash(input, duressSalt), duressHash)
        return when {
            normal -> PinResult.NORMAL
            duress -> PinResult.DURESS
            else -> PinResult.WRONG
        }
    }

    fun encode(): String = listOf(normalSalt, normalHash, duressSalt, duressHash).joinToString(":") { b64(it) }

    /** The same normal PIN with a new duress PIN, or null if [duress] isn't valid or is the normal PIN. Slow. */
    fun withDuress(duress: String): PinRecord? {
        if (!Pins.isValid(duress) || MessageDigest.isEqual(Pins.hash(duress, normalSalt), normalHash)) return null
        val salt = randomBytes(16)
        return PinRecord(normalSalt, normalHash, salt, Pins.hash(duress, salt))
    }

    companion object {
        fun decode(s: String): PinRecord {
            val p = s.split(':').map { b64d(it) }
            require(p.size == 4)
            return PinRecord(p[0], p[1], p[2], p[3])
        }
    }
}

object Pins {
    // ponytail: 4-8 digit PINs are only ~10^4-10^8 guesses, so the hash can't stop an offline brute force by itself.
    // The real protection is app-private storage with backups off; add a Keystore-held pepper if the threat model needs it.
    private const val ITERATIONS = 100_000

    fun isValid(pin: String) = pin.length in 4..8 && pin.all { it in '0'..'9' }

    /**
     * Slow (~0.1-0.3 s on a phone): call off the main thread. An empty [duress] = none set up yet: its slot holds
     * random bytes no PIN hashes to, so a check still computes both hashes and takes the same time.
     */
    fun create(pin: String, duress: String): PinRecord {
        require(isValid(pin) && (duress.isEmpty() || isValid(duress)) && pin != duress)
        val normalSalt = randomBytes(16)
        val duressSalt = randomBytes(16)
        return PinRecord(normalSalt, hash(pin, normalSalt), duressSalt, if (duress.isEmpty()) randomBytes(32) else hash(duress, duressSalt))
    }

    internal fun hash(pin: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256))
            .encoded
}

/**
 * PIN attempt limit: 5 free tries, then a wait of 30 s, doubling with every further wrong PIN, up to 15 min.
 * The SOS keeps sending while locked. NORMAL and DURESS both reset the count, so a duress PIN looks like success.
 */
object PinLock {
    private const val FREE = 5
    private const val FIRST_WAIT_MS = 30_000L
    const val MAX_WAIT_MS = 15 * 60_000L

    fun waitMs(fails: Int) = if (fails < FREE) 0L else minOf(FIRST_WAIT_MS shl (fails - FREE).coerceAtMost(10), MAX_WAIT_MS)

    /**
     * Milliseconds until the next try is allowed. [up] is the time since the phone started
     * (SystemClock.elapsedRealtime), which moving the clock can't change: while the phone hasn't restarted since the
     * lock, it decides. After a restart only the wall clock is left, and a lock further away than the longest wait
     * means the clock moved back: free.
     */
    fun remaining(prefs: SharedPreferences, now: Long, up: Long): Long {
        val at = prefs.getLong("pinLockAt", -1) // [up] when the lock was set
        val left = if (at in 0..up) prefs.getLong("pinLockUpUntil", 0) - up else prefs.getLong("pinLockUntil", 0) - now
        return left.takeIf { it in 1..MAX_WAIT_MS } ?: 0
    }

    /** Slow (two PBKDF2 hashes): call off the main thread. One at a time, so two PIN screens can't both count one miss. */
    @Synchronized
    fun check(prefs: SharedPreferences, pin: String, now: Long, up: Long): PinResult {
        if (remaining(prefs, now, up) > 0) return PinResult.LOCKED
        val record = prefs.getString("pins", null)?.let(PinRecord::decode) ?: return PinResult.WRONG
        val r = record.check(pin)
        prefs.edit(commit = true) {
            if (r == PinResult.WRONG) {
                val fails = prefs.getInt("pinFails", 0) + 1
                putInt("pinFails", fails)
                putLong("pinLockUntil", now + waitMs(fails))
                putLong("pinLockUpUntil", up + waitMs(fails))
                putLong("pinLockAt", up)
            } else {
                remove("pinFails")
                remove("pinLockUntil")
                remove("pinLockUpUntil")
                remove("pinLockAt")
            }
        }
        return r
    }
}
