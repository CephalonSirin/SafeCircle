package app.safecircle

import android.content.SharedPreferences

/** Minimal in-memory SharedPreferences so the storage glue runs on the JVM. */
internal class FakePrefs : SharedPreferences {
    val map = mutableMapOf<String, Any?>()
    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String?, defValue: String?) = map[key] as String? ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
    override fun getInt(key: String?, defValue: Int) = map[key] as Int? ?: defValue
    override fun getLong(key: String?, defValue: Long) = map[key] as Long? ?: defValue
    override fun getFloat(key: String?, defValue: Float) = map[key] as Float? ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean) = map[key] as Boolean? ?: defValue
    override fun contains(key: String?) = key in map
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val ops = mutableListOf<() -> Unit>()
        fun op(f: () -> Unit): SharedPreferences.Editor { ops += f; return this }
        override fun putString(key: String, value: String?) = op { map[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = op { map[key] = values }
        override fun putInt(key: String, value: Int) = op { map[key] = value }
        override fun putLong(key: String, value: Long) = op { map[key] = value }
        override fun putFloat(key: String, value: Float) = op { map[key] = value }
        override fun putBoolean(key: String, value: Boolean) = op { map[key] = value }
        override fun remove(key: String) = op { map.remove(key) }
        override fun clear() = op { map.clear() }
        override fun commit(): Boolean { ops.forEach { it() }; ops.clear(); return true }
        override fun apply() { commit() }
    }
}

/** In-memory stand-ins for the Room DAOs, with the same SQL semantics. */
internal class FakeOutbox : OutboxDao {
    val rows = linkedMapOf<String, Outgoing>()
    override suspend fun add(o: Outgoing) { rows.putIfAbsent(o.id, o) }
    override suspend fun all() = rows.values.sortedBy { it.created }
    override suspend fun tried(id: String, time: Long) { rows[id]?.let { rows[id] = it.copy(lastTry = time, tries = it.tries + 1) } }
    override suspend fun retryWaiting(before: Long) { rows.replaceAll { _, o -> if (o.lastTry < before) o.copy(lastTry = 0, tries = 0) else o } }
    override suspend fun dropType(type: String) { rows.values.removeIf { it.type == type } }
    fun clear() = rows.clear()
    override suspend fun sent(id: String) { rows.remove(id) }
    override suspend fun handedOver(id: String, time: Long) { rows[id]?.let { rows[id] = it.copy(sentAt = time) } }
    override suspend fun toText(id: String) { rows[id]?.let { rows[id] = it.copy(via = Outbox.TEXT, sentAt = 0, tries = 0, lastTry = 0) } }
    override suspend fun expire(before: Long) { rows.values.removeIf { it.created < before } }
    override fun observe() = kotlinx.coroutines.flow.flowOf(rows.values.toList())
    override suspend fun dropPerson(person: String) { rows.values.removeIf { it.person == person } }
}

internal class FakeSeen : SeenDao {
    val rows = mutableMapOf<String, Long>()
    override suspend fun has(id: String) = id in rows
    override suspend fun add(s: Seen) { rows.putIfAbsent(s.id, s.time) }
    override suspend fun prune(before: Long) { rows.values.removeIf { it < before } }
}

internal class FakeEntries : EntryDao {
    val rows = linkedMapOf<String, Entry>()
    override suspend fun add(e: Entry) { rows.putIfAbsent(e.id, e) }
    override fun observe() = kotlinx.coroutines.flow.flowOf(rows.values.sortedByDescending { it.time })
    override suspend fun prune(before: Long) { rows.values.removeIf { it.time < before } }
    override suspend fun dropSample() { rows.keys.removeIf { it.startsWith("dev-h-") } }
}

/** Two phones paired through the real Pairing code, as on the S24 test: (me, Sam). */
internal fun paired(confirm: Boolean = true): Pair<FakePrefs, FakePrefs> {
    val me = FakePrefs()
    val sam = FakePrefs()
    val myCode = Pairing.ownCode(me, "9000000100", "Avery")
    val samCode = Pairing.ownCode(sam, "9000000200", "Sam")
    Pairing.complete(me, myCode, samCode.encode())
    Pairing.complete(sam, samCode, myCode.encode())
    if (confirm) Pairing.confirm(me)
    Pairing.confirm(sam)
    return me to sam
}
