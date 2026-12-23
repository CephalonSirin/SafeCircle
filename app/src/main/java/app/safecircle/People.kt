package app.safecircle

import android.content.SharedPreferences
import androidx.core.content.edit

// ---- Rules (Android-free, unit-tested) ----

/*
 * Circles (M10). Every person is paired one to one with their own keys, exactly like the single partner before.
 * A circle is only a label on this phone ("Partner", "Family", "Friends") that decides what that person gets.
 *
 * Storage: one person = a view of the main prefs in which that person's keys ([People.KEYS]) live under
 * "p.<id>.". The first person keeps the plain keys (id ""), so a pairing from before circles is person "" with no
 * migration at all. Every other key reads straight through to the main prefs, so every rule that takes prefs
 * (Inbox, Outbox, Missed, Live, ...) works per person unchanged. Given the main prefs instead, the rules that fan
 * out (queueText, Inbox routing, Missed) mean "everyone".
 */
class PersonPrefs(val base: SharedPreferences, val id: String) : SharedPreferences {
    private val prefix = if (id.isEmpty()) "" else "p.$id."
    private fun k(key: String?) = if (key in People.KEYS) prefix + key else key

    override fun getAll(): MutableMap<String, *> = base.all
    override fun getString(key: String?, defValue: String?) = base.getString(k(key), defValue)
    override fun getStringSet(key: String?, defValues: MutableSet<String>?) = base.getStringSet(k(key), defValues)
    override fun getInt(key: String?, defValue: Int) = base.getInt(k(key), defValue)
    override fun getLong(key: String?, defValue: Long) = base.getLong(k(key), defValue)
    override fun getFloat(key: String?, defValue: Float) = base.getFloat(k(key), defValue)
    override fun getBoolean(key: String?, defValue: Boolean) = base.getBoolean(k(key), defValue)
    override fun contains(key: String?) = base.contains(k(key))
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = base.registerOnSharedPreferenceChangeListener(l)
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = base.unregisterOnSharedPreferenceChangeListener(l)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val e = base.edit()
        fun op(f: () -> Unit): SharedPreferences.Editor { f(); return this }
        override fun putString(key: String?, value: String?) = op { e.putString(k(key), value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = op { e.putStringSet(k(key), values) }
        override fun putInt(key: String?, value: Int) = op { e.putInt(k(key), value) }
        override fun putLong(key: String?, value: Long) = op { e.putLong(k(key), value) }
        override fun putFloat(key: String?, value: Float) = op { e.putFloat(k(key), value) }
        override fun putBoolean(key: String?, value: Boolean) = op { e.putBoolean(k(key), value) }
        override fun remove(key: String?) = op { e.remove(k(key)) }
        override fun clear() = op { People.KEYS.forEach { e.remove(prefix + it) } } // only this person's keys
        override fun commit() = e.commit()
        override fun apply() = e.apply()
    }

    override fun equals(other: Any?) = other is PersonPrefs && other.id == id && other.base === base
    override fun hashCode() = id.hashCode()
}

/** [name] is a default circle's word in this phone's language, or the name the user typed. [prec]: how exact your spot is in their check-ins ([Fuzzy]). */
class Circle(val id: String, val name: Txt, val share: Int, val prec: Int = Fuzzy.EXACT)

object People {
    const val MAX = 8 // a list that stays readable; Outbox keeps an SOS to everyone inside the texting limits

    // What a circle shares (bits). The K message tells each person what they get, so their phone knows what to expect.
    const val CHECKINS = 1 // hourly check-ins with location, and pauses
    const val SOS = 2 // SOS, "I'm safe", practice alerts
    const val ALERTS = 4 // night watch, trip timer, location off, low battery
    const val LIVE = 8 // live view
    const val ROUTE = 16 // the route, about every 30 s, all the time (M11)
    const val PLACES = 32 // arriving at and leaving saved places (M11)

    /** One person's keys. Everything else (PINs, own SOS, pause, settings) is this phone's own and shared by all. */
    val KEYS = setOf(
        "myPub", "pairPriv", "prk", "partnerPub", "partnerName", "partnerPhone", "pairConfirmed",
        "partnerHeard", "partnerCheckInTime", "partnerCheckIn", "partnerUnverified", "partnerPause", "partnerAlert",
        "missedFor", "dataOkAt", "dataMisses", "partnerLeft", "partnerSos", "partnerPractice", "partnerClockOff",
        "netOkAt", "liveDeclined", "circle", "textBackup", "partnerShares", "num", "pretend", "partnerTrailAt", "partnerJourney", "partnerMedical", "partnerMedicalAt", "partnerPhoto",
        "replyOutAt", "partnerReply", "replyNoteAt", "partnerVia", "partnerPlace",
        "tempUntil", "tempTrip", "tempCover", "quietUntil", "quietSos", "quietDuress", "quietHidden", "quietSaid", "areaCell", // M17: [TempShare], [Quiet], [Fuzzy]
        "audioMine", "audioTheirs", "audioTheirsAt", "audioTheirsId", "audioHidden", // M23a: [LiveAudio] opt-in, both ways
        "videoMine", "videoTheirs", "videoHidden", // M23b: the video switch, both ways
        "sosSeen", "circleShown", Covert.GONE_KEY, // per person, or one person's state would land on everyone
    )

    /** Before M20 a default circle's English word was saved like a typed name; reading it back means the default. */
    private val OLD_NAMES = mapOf("partner" to "Partner", "family" to "Family", "friends" to "Friends") // lang-ok

    private val DEFAULTS = listOf(
        Circle("partner", txt(R.string.circle_partner), CHECKINS or SOS or ALERTS or LIVE),
        Circle("family", txt(R.string.circle_family), CHECKINS or SOS or ALERTS),
        Circle("friends", txt(R.string.circle_friends), SOS),
    )

    fun main(prefs: SharedPreferences) = if (prefs is PersonPrefs) prefs.base else prefs

    private fun extra(m: SharedPreferences) = m.getString("people", "")!!.split(',').filter { it.isNotEmpty() }

    /** Every person, finished pairings or not. Person "" exists once it has a key (the onboarding pairing). */
    fun ids(prefs: SharedPreferences): List<String> {
        val m = main(prefs)
        return (if (m.contains("myPub")) listOf("") else emptyList()) + extra(m)
    }

    /** A person view is itself; the main prefs are everyone. */
    fun of(prefs: SharedPreferences): List<PersonPrefs> = if (prefs is PersonPrefs) listOf(prefs) else ids(prefs).map { PersonPrefs(prefs, it) }

    fun confirmed(prefs: SharedPreferences) = of(prefs).filter { Pairing.isConfirmed(it) }

    fun get(prefs: SharedPreferences, id: String) = PersonPrefs(main(prefs), id)

    fun name(p: SharedPreferences) = p.getString("partnerName", null) ?: "?" // lang-ok: pairing always stores a name; this is only a guard

    /** Room for one more (pairings still being set up count too). */
    fun canAdd(prefs: SharedPreferences) = ids(prefs).size < MAX

    /**
     * A new, empty person to pair with: the plain slot if it's free, else a fresh id. It gets its own key pair at
     * once, so every pairing has its own keys. Text backup for check-ins starts off once someone else is paired
     * (with several people check-ins go over the internet; SMS is kept for SOS and alerts).
     */
    fun add(prefs: SharedPreferences, circle: String): PersonPrefs {
        val m = main(prefs)
        val others = confirmed(m).isNotEmpty()
        val num = (of(m).maxOfOrNull { it.getInt("num", 0) } ?: 0) + 1
        // The plain slot only once: after its person is removed, their late receipts and relay pick-ups must not
        // land on whoever comes next.
        val p = if (!m.contains("myPub") && !m.getBoolean("plainGone", false)) get(m, "") else {
            val id = b64(randomBytes(6))
            m.edit(commit = true) { putString("people", (extra(m) + id).joinToString(",")) }
            get(m, id)
        }
        Pairing.ownPublicKey(p)
        p.edit(commit = true) {
            putString("circle", circle)
            putInt("num", num)
            if (others) putBoolean("textBackup", false)
        }
        return p
    }

    /** Forgets one person: their keys and their place in the list. Nobody else is touched. */
    fun forget(p: PersonPrefs) {
        p.edit(commit = true) { clear() }
        p.base.edit(commit = true) {
            if (p.id.isEmpty()) putBoolean("plainGone", true) else putString("people", (extra(p.base) - p.id).joinToString(","))
        }
    }

    // Circles. Until the user changes one, the three defaults stand.

    /** [cover] (duress-R): as the screens show them, with what the duress PIN only pretended to take away. */
    fun circles(prefs: SharedPreferences, cover: Boolean = false): List<Circle> {
        val m = main(prefs)
        val ids = m.getString("circles", null) ?: return DEFAULTS
        return ids.split(',').filter { it.isNotEmpty() }.map { id ->
            val d = DEFAULTS.firstOrNull { it.id == id }
            val share = m.getInt("circle.$id.share", d?.share ?: SOS)
            val prec = m.getInt("circle.$id.prec", Fuzzy.EXACT)
            Circle(
                id, m.getString("circle.$id.name", null)?.takeUnless { it == OLD_NAMES[id] }?.let { txt(R.string.names_one, it) } ?: d?.name ?: txt(R.string.circle_fallback),
                if (cover) m.getInt("circle.$id.shownShare", share) else share, if (cover) m.getInt("circle.$id.shownPrec", prec) else prec,
            )
        }
    }

    private fun save(m: SharedPreferences, list: List<Circle>) = m.edit(commit = true) {
        putString("circles", list.joinToString(",") { it.id })
        list.forEach {
            if (it.name.id == R.string.names_one) putString("circle.${it.id}.name", it.name.args[0] as String) else remove("circle.${it.id}.name")
            putInt("circle.${it.id}.share", it.share)
            putInt("circle.${it.id}.prec", it.prec)
        }
    }

    fun circle(p: SharedPreferences, cover: Boolean = false): Circle {
        val all = circles(p, cover)
        val id = (if (cover) p.getString("circleShown", null) else null) ?: p.getString("circle", null) ?: "partner" // the pairing from before circles was "the partner"
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    /**
     * [keep] (duress-R: the duress PIN, or a change that needed no PIN): nothing really shared goes, only what is added
     * (they may be the ones asking for it); the screens show [share] all the same. Without [keep] it applies as it is.
     */
    fun setShare(prefs: SharedPreferences, id: String, share: Int, keep: Boolean = false) {
        val real = (circles(prefs).firstOrNull { it.id == id } ?: return).share.let { if (keep) it or share else share }
        save(main(prefs), circles(prefs).map { if (it.id == id) Circle(it.id, it.name, real, it.prec) else it })
        main(prefs).edit(commit = true) { if (real == share) remove("circle.$id.shownShare") else putInt("circle.$id.shownShare", share) }
    }

    /** Precision, as [setShare]: under [keep] only a more exact spot really applies. */
    fun setPrec(prefs: SharedPreferences, id: String, prec: Int, keep: Boolean = false) {
        val real = (circles(prefs).firstOrNull { it.id == id } ?: return).prec.let { if (keep) minOf(it, prec) else prec }
        save(main(prefs), circles(prefs).map { if (it.id == id) Circle(it.id, it.name, it.share, real) else it })
        main(prefs).edit(commit = true) { if (real == prec) remove("circle.$id.shownPrec") else putInt("circle.$id.shownPrec", prec) }
    }

    /** Moves [p] to circle [to]. [keep] (duress-R): only on screen; they go on getting what their real circle gives. */
    fun move(p: SharedPreferences, to: String, keep: Boolean = false) = p.edit(commit = true) {
        if (!keep) putString("circle", to)
        if (keep && to != (p.getString("circle", null) ?: "partner")) putString("circleShown", to) else remove("circleShown")
    }

    fun addCircle(prefs: SharedPreferences, name: String): Circle {
        val c = Circle(b64(randomBytes(6)), txt(R.string.names_one, name), SOS)
        save(main(prefs), circles(prefs) + c)
        return c
    }

    /** Only an empty circle, and never the last one. */
    fun deleteCircle(prefs: SharedPreferences, id: String): Boolean {
        val all = circles(prefs)
        if (all.size <= 1 || of(main(prefs)).any { circle(it).id == id }) return false
        save(main(prefs), all.filter { it.id != id })
        return true
    }

    /**
     * Who gets a text, by its OUTBOX ROW label (what it looks like), not the sealed type: a duress all-clear is a
     * hidden SOS queued under the all-clear's label, and a hidden duress update takes a check-in's place, so they
     * must reach exactly the people the real thing would. 0 = sent to one person on purpose (U, K, W).
     */
    fun kind(row: String) = when (row) {
        "C", "H", "J", "P" -> CHECKINS // "J": a duress-R alert sent instead of asking on screen ([Covert.secretly])
        "S", "E", "T" -> SOS
        "N", "R", "L", "B", "Z" -> ALERTS
        "A" -> PLACES
        else -> 0
    }

    /**
     * While [Quiet] pauses sharing with [p], only their SOS gets through, and only if allowed (a hidden duress update,
     * row "H", is an SOS too). Messages sent to one person on purpose (kind 0) always go. [cover]: as this phone
     * shows it, where a pause started with the duress PIN looks like a real one (screens that say who is told).
     */
    fun gets(p: SharedPreferences, row: String, now: Long = System.currentTimeMillis(), cover: Boolean = false): Boolean {
        val k = kind(row)
        if (k == 0) return true
        if (circle(p, cover).share and k == 0) return false
        val held = if (cover) Quiet.on(p, now) else Quiet.blocks(p, now)
        return !held || (Quiet.sos(p) && (k == SOS || row == "H" || row == "J"))
    }

    /**
     * What [p] gets from this phone right now: their circle, plus route and live map while you share them for a while.
     * [cover]: as this phone shows it, where a share stopped with the duress PIN already looks ended.
     */
    fun share(p: SharedPreferences, now: Long = System.currentTimeMillis(), cover: Boolean = false) = circle(p, cover).share or TempShare.bits(p, now, cover)

    /** Check-ins may also go by SMS (on for the first person, off for later ones; the user can change it). */
    fun textBackup(p: SharedPreferences) = p.getBoolean("textBackup", true)

    /** "Mum", "Mum and Dad", "Mum, Dad and 2 more", or "nobody". */
    fun names(list: List<SharedPreferences>) = join(list.map { name(it) })

    fun join(n: List<String>): Txt {
        return when (n.size) {
            0 -> txt(R.string.nobody)
            1 -> txt(R.string.names_one, n[0])
            2 -> txt(R.string.names_two, n[0], n[1])
            3 -> txt(R.string.names_three, n[0], n[1], n[2])
            else -> plural(R.plurals.names_more, n.size - 2, n[0], n[1], n.size - 2)
        }
    }

    fun nobody(t: Txt) = t.id == R.string.nobody

    /** The people who get [row] texts, by name, for screens that say who is told. */
    fun who(prefs: SharedPreferences, row: String) = names(confirmed(prefs).filter { !Covert.gone(it) && gets(it, row, cover = true) })

    /** Notification id for this person: the old fixed ids for person "", their own block (by their number) for everyone else. */
    fun note(p: SharedPreferences, base: Int) =
        if (p !is PersonPrefs || p.id.isEmpty()) base else 1000 + p.getInt("num", (p.id.hashCode() and 0xFFF) + 100) * 64 + base

    /** Whether anyone gets this phone's SOS. Without that, nothing may start one (shake, countdown). */
    fun anySos(prefs: SharedPreferences) = confirmed(prefs).any { gets(it, "S", cover = true) } // as shown: a duress pause reads like a real one

    /**
     * Tells one person what their circle shares, so their phone only expects what's coming (sent on changes).
     * [duress]: the same-looking message, but their phone keeps expecting what it did and raises the alarm.
     */
    suspend fun announce(p: PersonPrefs, outbox: OutboxDao, now: Long, c: CheckIn, duress: Boolean = false) = circle(p).let { k ->
        // q: how exact the spots are; t/a: route and live map for a while (minutes, so it fits one text; older apps ignore both).
        val q = if (k.prec == Fuzzy.EXACT) "" else "q=${k.prec} "
        queueText(p, outbox, 'K', "k=${k.share} " + q + TempShare.field(p, now) + (if (duress) "d=1 " else "") + c.encode(), now)
    }

    /**
     * Only taking something away needs the PIN (a switch turned off, a less exact spot): so nobody holding the phone can
     * stop your sharing. Giving more needs none, so live view can be switched on fast in an emergency. (Later a hidden
     * setting lets the user choose what needs a PIN.)
     */
    fun needsPin(old: Int, new: Int, oldPrec: Int = Fuzzy.EXACT, newPrec: Int = Fuzzy.EXACT) =
        old and new.inv() != 0 || newPrec > oldPrec
}
