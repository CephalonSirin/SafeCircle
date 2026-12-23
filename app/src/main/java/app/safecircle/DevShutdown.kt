package app.safecircle

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/** DEV ONLY (Settings > Testing > People): switching off and back on (M23a), both ways. Never shows coordinates. */
@Composable
fun DevShutdown(t: String, asTest: (suspend (PersonPrefs) -> String) -> Any) {
    val context = LocalContext.current
    Text("Switching off (M23a)", style = MaterialTheme.typography.titleSmall)
    SecondaryButton("Pretend my phone is switching off", { asTest { DevPower.mine(context, it, on = false) } }, Modifier.fillMaxWidth())
    SecondaryButton("Pretend my phone came back on", { asTest { DevPower.mine(context, it, on = true) } }, Modifier.fillMaxWidth())
    SecondaryButton("$t: phone switching off", { asTest { DevPower.theirs(context, it, on = false) } }, Modifier.fillMaxWidth())
    SecondaryButton("$t: back on (without warning)", { asTest { DevPower.theirs(context, it, on = true) } }, Modifier.fillMaxWidth())
}

object DevPower {
    /**
     * The real send path ([Shutdown.rush]: relay and SMS at once, 8 s at most) with an X to the test person, who has no
     * number, so only the server copy goes. No switch-off mark is written, so the next real restart isn't affected.
     */
    suspend fun mine(context: Context, who: PersonPrefs, on: Boolean): String {
        val p = Pairing.load(who) ?: return "Not paired."
        val prefs = context.prefs()
        val now = System.currentTimeMillis()
        val start = SystemClock.elapsedRealtime()
        val c = context.checkInNow()
        val id = Messages.newId()
        val row = Outgoing(id, "", Messages.seal(p.sendKey, Shutdown.TYPE, Shutdown.body(on, false, c), now / 1000, id), now, type = "X", person = who.id)
        val server = Shutdown.rush(context, listOf(row)) == 1
        val took = SystemClock.elapsedRealtime() - start
        val spot = Locate.best(context)?.let { "${if (it.accuracy < 0) "accuracy unknown" else "${it.accuracy.toInt()} m"}, ${(now - it.time) / 1000} s old" } ?: "no saved spot"
        val real = People.names(Shutdown.to(prefs, now).filterNot { DevRelay.stand(it) }).get(context)
        val sw = prefs.getBoolean(if (on) Shutdown.ON_KEY else Shutdown.OFF_KEY, true)
        return "\"${if (on) "Back on" else "Switching off"}\" to ${People.name(who)}: ${if (server) "on the server" else "not on the server (relay not connected)"} after $took ms. " +
            "Battery ${c.battery}%, spot $spot. For real it goes to $real${if (sw) "" else " (but its switch is off, so nobody)"}. " +
            "Boot count ${Shutdown.bootCount(context)}, last boot seen ${prefs.getInt("aliveBoot", -1)}, switch-off mark ${if (prefs.contains("offBoot")) "waiting" else "none"}."
    }

    /** An X "from" the test person, straight into this phone's receive path, about 400 m north of this phone. */
    suspend fun theirs(context: Context, who: PersonPrefs, on: Boolean): String {
        val p = Pairing.load(who) ?: return "Not paired."
        val fix = Db.get(context).fixes().latest(1).firstOrNull()
        val c = if (fix == null) CheckIn(37) else CheckIn(37, fix.lat + 0.0036, fix.lon, 20, Messages.now())
        val r = Inbox.handle(context, "relay", Messages.seal(p.recvKey, Shutdown.TYPE, Shutdown.body(on, forced = on, c)), who.id)
        return if (r == Inbound.APPLIED) "Done. A notification (tap it: ${if (on) "the app" else "directions"}) and a History line." else "Not applied: $r"
    }
}
