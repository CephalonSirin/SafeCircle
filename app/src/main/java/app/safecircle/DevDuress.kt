package app.safecircle

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

/**
 * DEV ONLY (duress-R, Settings > Testing > People): the general duress rule. The switches themselves are tried with
 * your duress PIN on their own pages (Night watch, Inactivity, Alarms, Internet, Duress PIN, a journey, a circle,
 * a person); these buttons show the hidden state, act as the test person, and undo it. Removed in the public clone.
 */
@Composable
fun DevDuress(t: String, asTest: (suspend (PersonPrefs) -> String) -> Any) {
    val context = LocalContext.current
    Text("The duress rule (duress-R)", style = MaterialTheme.typography.titleSmall)
    SecondaryButton("What the duress PIN is hiding", { asTest { DevCovert.state(context) } }, Modifier.fillMaxWidth())
    SecondaryButton("$t: turned something off under duress", { asTest { DevCovert.notice(context, it) } }, Modifier.fillMaxWidth())
    SecondaryButton("Remove $t with the duress PIN", { asTest { DevCovert.remove(context, it) } }, Modifier.fillMaxWidth())
    SecondaryButton("Undo every duress pretend (shows the real state)", { asTest { DevCovert.undo(context) } }, Modifier.fillMaxWidth())
}

object DevCovert {
    fun state(context: Context): String {
        val prefs = context.prefs()
        val now = System.currentTimeMillis()
        val lines = Covert.SWITCHES.filter { Covert.hidden(prefs, it) }.map { "$it looks off, still on" } +
            People.circles(prefs).filter { c -> People.circles(prefs, cover = true).first { it.id == c.id }.let { it.share != c.share || it.prec != c.prec } }
                .map { "circle ${it.id} shows less than it really shares" } +
            People.confirmed(prefs).filter { it.contains("circleShown") }.map { "${People.name(it)} shows in another circle" } +
            People.confirmed(prefs).filter(Covert::gone).map { "${People.name(it)} looks removed, still paired" } +
            listOfNotNull(
                Covert.tripAt(prefs)?.let { "a hidden journey tells people at ${clock(it)}" },
                "the circle hasn't been told yet (next hourly check-in)".takeIf { prefs.getBoolean(Covert.NOTE_KEY, false) },
                "paused with the duress PIN: check-ins and night watch keep going".takeIf { Pause.active(prefs, now) && Pause.duress(prefs) },
            )
        return if (lines.isEmpty()) "Nothing hidden: everything is as it looks." else lines.joinToString("\n") { "• $it" } // lang-ok
    }

    /** A "K d=1" notice from [who] into this phone's receive path: the duress alarm notification and a History line. */
    suspend fun notice(context: Context, who: PersonPrefs): String {
        val p = Pairing.load(who) ?: return "Not paired."
        val r = Inbox.handle(context, "relay", Messages.seal(p.recvKey, 'K', "d=1 " + CheckIn(55).encode()), who.id)
        return if (r == Inbound.APPLIED) "Done: a duress alarm (\"used their duress PIN\") and a History line." else "Not applied: $r"
    }

    /** What [removePerson] with the duress PIN leaves on this phone, without its hidden SOS (that would go to your real people). */
    fun remove(context: Context, who: PersonPrefs): String {
        who.edit(commit = true) { putBoolean(Covert.GONE_KEY, true) }
        Watch.afterChange(context)
        return "${People.name(who)} is gone from every list, the map and History, but still paired. \"Undo every duress pretend\" brings them back. " +
            "(The real duress removal also starts a hidden SOS; this button doesn't.)"
    }

    /** Takes away every pretend, so the screens show the real state again. Sends nothing. */
    fun undo(context: Context): String {
        Covert.reveal(context.prefs())
        return "Done: everything shows as it really is."
    }
}
