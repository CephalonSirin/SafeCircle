package app.safecircle

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- Pairing with one person (onboarding's first person, and Add person) ----

/** One pairing in progress. */
class PairFlow(val p: PersonPrefs) {
    var scanning by mutableStateOf(false)
    var error by mutableStateOf<Txt?>(null)
    var partner by mutableStateOf(p.getString("partnerName", null))
    var confirmed by mutableStateOf(Pairing.isConfirmed(p))

    fun complete(mine: PairCode, text: String?) {
        error = if (text == null) txt(R.string.pair_no_code_in_picture) else Pairing.complete(p, mine, text)
        partner = p.getString("partnerName", null)
    }

    /** Start over: a fresh key, nothing scanned. The circle and text-backup choice stay. */
    fun restart() {
        val circle = p.getString("circle", null)
        val backup = p.getBoolean("textBackup", true)
        p.edit(commit = true) {
            clear()
            circle?.let { putString("circle", it) }
            putBoolean("textBackup", backup)
        }
        Pairing.ownPublicKey(p)
        partner = null
        confirmed = false
        error = null
    }
}

/** The camera, full screen while scanning. Show it instead of the page while it returns true. */
@Composable
fun PairScanner(flow: PairFlow, mine: () -> PairCode): Boolean {
    if (!flow.scanning) return false
    QrScanner(
        onResult = {
            flow.scanning = false
            flow.complete(mine(), it)
        },
        onCancel = { flow.scanning = false },
    )
    return true
}

/**
 * This phone's code (shown, or sent as a picture), theirs (scanned, or picked from photos), then the 6 digits both
 * phones must show. [phone] is this phone's own number: it goes into the code, so it's locked once they've scanned.
 */
@Composable
fun PairingPanel(flow: PairFlow, myName: String, phone: String, onPhone: (String) -> Unit, onConfirm: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val myPhone = phone.filter { it.isDigit() || it == '+' }
    val mine = { Pairing.ownCode(flow.p, myPhone, myName.trim()) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) flow.scanning = true else flow.error = txt(R.string.pair_camera_needed)
    }
    // Pairing at a distance: their code from a picture (Android's photo picker, no permission needed).
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { flow.complete(mine(), withContext(Dispatchers.Default) { decodeQr(context, uri) }) }
    }
    val paired = flow.partner
    OutlinedTextField(
        phone, { onPhone(it.take(20)) }, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.pair_your_number)) }, singleLine = true,
        supportingText = { Text(stringResource(R.string.pair_your_number_text)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        enabled = paired == null, // the number is baked into the pairing keys
    )
    val hasCode = PairCode.PHONE.matches(myPhone)
    if (hasCode) {
        val code = remember(myPhone, myName, paired) { mine().encode() }
        val qr by produceState<ImageBitmap?>(null, code) { value = withContext(Dispatchers.Default) { qrBitmap(code) } } // drawn off the main thread
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) { qr?.let { Image(it, stringResource(R.string.pair_your_code), Modifier.fillMaxSize()) } }
    } else {
        Text(stringResource(R.string.pair_enter_number))
    }
    // Sending your code stays possible after you've added theirs: they still need yours.
    SecondaryButton(stringResource(R.string.pair_send_code), { shareQr(context, mine().encode()) }, Modifier.fillMaxWidth(), enabled = hasCode)
    if (paired == null) {
        SecondaryButton(stringResource(R.string.pair_scan), {
            flow.error = null
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) flow.scanning = true
            else camera.launch(Manifest.permission.CAMERA)
        }, Modifier.fillMaxWidth(), enabled = hasCode)
        SecondaryButton(stringResource(R.string.pair_from_photos), {
            flow.error = null
            photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }, Modifier.fillMaxWidth(), enabled = hasCode)
    } else {
        Panel {
            Text(stringResource(R.string.pair_paired_with, paired, flow.p.getString("partnerPhone", "") ?: ""), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.pair_compare, Pairing.load(flow.p)?.confirmCode ?: "", paired),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (flow.confirmed) {
            StatusPill(stringResource(R.string.pair_confirmed), Tone.OK)
        } else {
            MainButton(stringResource(R.string.pair_match), {
                Pairing.confirm(flow.p)
                dropSharedQr(context)
                flow.confirmed = true
                onConfirm()
            }, Modifier.fillMaxWidth())
            TextButton(onClick = {
                scope.launch(Dispatchers.IO) { Db.get(context).outbox().dropPerson(flow.p.id) }
                flow.restart()
            }) { Text(stringResource(R.string.pair_start_over_button)) }
        }
    }
    flow.error?.let { Text(it.str(), color = MaterialTheme.colorScheme.error) }
}

// ---- Circles ----

/** "check-ins, SOS and alerts" */
@Composable
fun shareWords(share: Int): String {
    val w = listOfNotNull(
        R.string.share_w_checkins.takeIf { share and People.CHECKINS != 0 }, R.string.share_sos.takeIf { share and People.SOS != 0 },
        R.string.share_w_alerts.takeIf { share and People.ALERTS != 0 }, R.string.share_w_live.takeIf { share and People.LIVE != 0 },
        R.string.share_w_route.takeIf { share and People.ROUTE != 0 }, R.string.share_w_places.takeIf { share and People.PLACES != 0 },
    ).map { stringResource(it) }
    return when (w.size) {
        0 -> stringResource(R.string.share_w_nothing)
        1 -> w[0]
        else -> stringResource(R.string.names_two, w.dropLast(1).joinToString(", "), w.last())
    }
}

/** "Gets your check-ins and SOS", or "Nothing is shared yet". */
@Composable
private fun circleGets(share: Int) = if (share == 0) stringResource(R.string.circle_gets_nothing) else stringResource(R.string.circle_gets, shareWords(share))

/** Pick-one list of circles, plus a new one. */
@Composable
fun CirclePicker(prefs: SharedPreferences, selected: String, onPick: (String) -> Unit) {
    var circles by remember { mutableStateOf(People.circles(prefs, cover = true)) }
    var naming by remember { mutableStateOf(false) }
    Block {
        circles.forEachIndexed { i, c ->
            if (i > 0) BlockDivider()
            RadioBlockRow(circleIcon(c.id), c.name.str(), circleGets(c.share), c.id == selected) { onPick(c.id) }
        }
        BlockDivider()
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { naming = true }.padding(horizontal = 14.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(LineIcons.plus, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.circle_new), style = MaterialTheme.typography.titleSmall)
        }
    }
    if (naming) NewCircleDialog(prefs, { naming = false }) { c -> circles = People.circles(prefs, cover = true); onPick(c.id) }
}

@Composable
private fun NewCircleDialog(prefs: SharedPreferences, dismiss: () -> Unit, made: (Circle) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.circle_new)) },
        text = {
            OutlinedTextField(name, { v -> name = v.filterNot { it.isISOControl() }.take(24) }, singleLine = true, label = { Text(stringResource(R.string.name)) })
        },
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                made(People.addCircle(prefs, name.trim()))
            }, enabled = name.isNotBlank()) { Text(stringResource(R.string.add)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Tells everyone in [people] what their circle shares now, and sends it. [duress]: the change stays exactly as shown
 * and a hidden SOS starts with the next hourly check-in, so nothing different shows on this phone. When it takes
 * something away ([away]) their phones are also told it was under duress (a same-looking message) and keep expecting
 * what they had; when it gives them more, they get a normal message: they may be the ones forcing it (M17).
 */
private suspend fun announce(context: Context, people: List<PersonPrefs>, duress: Boolean = false, away: Boolean = true) = withContext(Dispatchers.IO + NonCancellable) { // leaving the page at once must not leave them untold
    Sos.step(context) { p, o, n, c ->
        people.forEach { People.announce(it, o, n, c, duress && away) }
        if (duress) Sos.startHidden(p, o, n, c, row = null)
    }
    Watch.afterChange(context)
    SyncService.start(context, fromBackground = false) // live view and alarms follow the new sharing
}

/** The duress PIN where the real PIN sends nothing (Add person): a hidden SOS that starts with the next hourly check-in. */
private suspend fun quietDuress(context: Context) = withContext(NonCancellable + Dispatchers.IO) {
    Sos.step(context) { p, o, n, c -> Sos.startHidden(p, o, n, c, row = null) }
    Watch.afterChange(context)
}

/**
 * Removes one person behind the PIN and tells only them (best effort). The duress PIN looks the same, but their
 * last text is a hidden duress SOS instead, and the hidden SOS keeps going to everyone else as after a duress cancel.
 * duress-R: with the duress PIN they stay paired and keep getting everything; this phone just never shows them again.
 */
internal suspend fun removePerson(context: Context, p: PersonPrefs, duress: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
    if (!duress) { // duress-R: they stay paired, so what waits for them still goes and their trail stays
        Db.get(context).outbox().dropPerson(p.id)
        Db.get(context).trail().forget(p.id)
    }
    runCatching {
        Sos.step(context) { _, o, n, c -> if (duress) Sos.startHidden(p, o, n, c, "U", Outbox.TEXT) else queueText(p, o, 'U', c.encode(), n, via = Outbox.TEXT) }
    }
    val nm = NotificationManagerCompat.from(context)
    listOf(1, 10, 11, 22, 23, 24, 25, 28, 41, Notes.REPLY_ID).forEach { nm.cancel(People.note(p, it)); Siren.stop(context, People.note(p, it)) }
    if (duress) {
        p.edit(commit = true) { putBoolean(Covert.GONE_KEY, true) }
        return@withContext Watch.afterChange(context)
    }
    People.forget(p)
    withContext(Photos.queue) { Photos.forget(context, p.id) } // after any picture of theirs still being saved
    RelayLink.start(context) // detaches their room (and takes our picture out of it)
    Watch.afterChange(context)
}

// ---- Settings > People ----

/**
 * Everyone, grouped by circle. A circle's line says what it gets; tapping it changes that. Tapping a person opens
 * them (their circle, text backup, remove). [open] is "circle:<id>", "person:<id>", "new" (pick a circle) or "add:<id>".
 */
@Composable
fun PeopleScreen(prefs: SharedPreferences, start: String? = null, onBack: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(start) } // a person page opens one person's settings straight away
    var tick by remember { mutableIntStateOf(0) }
    var returnTo by rememberSaveable { mutableStateOf<String?>(null) } // a circle opened from a person page goes back to it
    val close: () -> Unit = {
        if (returnTo != null) { open = returnTo; returnTo = null }
        else if (start != null && open == start) onBack() else open = null
        tick++
    }
    val context = LocalContext.current
    BackHandler(enabled = open == null, onBack = onBack)
    Swap(open, { if (it == null) 0 else 1 }) { shown ->
        val id = shown?.substringAfter(':')
        when {
            shown == null -> PeopleList(prefs, tick, onBack) { open = it }
            // Someone holding the phone must not quietly pair their own phone: the PIN first.
            shown == "pin" -> {
                BackHandler(onBack = close)
                PinEntry(prefs, onBack = close, title = stringResource(R.string.pin_add_someone), red = false) { duress ->
                    if (duress) quietDuress(context)
                    open = "new"
                }
            }
            shown.startsWith("circle:") -> CirclePage(prefs, id!!, close) { open = "person:$it" }
            shown.startsWith("person:") -> PersonPage(People.get(prefs, id!!), close) { circle -> returnTo = shown; open = "circle:$circle" }
            shown == "new" -> NewPerson(prefs, close) { open = "add:$it" }
            else -> AddPerson(People.get(prefs, id!!), close)
        }
    }
}

@Composable
private fun PeopleList(prefs: SharedPreferences, closed: Int, onBack: () -> Unit, go: (String) -> Unit) {
    var tick2 by remember { mutableIntStateOf(0) } // a new circle shows at once
    val tick = closed + rememberPrefsTick(prefs) + tick2
    val people = remember(tick) { People.of(prefs).filterNot(Covert::gone) } // duress-R: removed with the duress PIN
    Page(stringResource(R.string.people), onBack) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PageIntro(stringResource(R.string.people_text), how = listOf(stringResource(R.string.people_how)))
            remember(tick) { People.circles(prefs, cover = true) }.forEach { c ->
                val members = people.filter { People.circle(it, cover = true).id == c.id }
                Block {
                    BlockRow(
                        circleIcon(c.id), c.name.str(),
                        (if (members.isEmpty()) stringResource(R.string.circle_none) else pluralStringResource(R.plurals.circle_count, members.size, members.size)) + " · " + circleGets(c.share),
                        onClick = { go("circle:${c.id}") },
                        trailing = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.circle_change, c.name.str()), tint = MaterialTheme.colorScheme.outline) },
                    )
                    if (members.isEmpty()) Text(stringResource(R.string.nobody_yet), Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    members.forEach { p ->
                        val named = p.getString("partnerName", null)
                        Row(
                            Modifier.fillMaxWidth().clickable(role = Role.Button) { go(if (Pairing.isConfirmed(p)) "person:${p.id}" else "add:${p.id}") }.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SmallAvatar(p, 32)
                            Text(named ?: stringResource(R.string.people_new_person), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            if (!Pairing.isConfirmed(p)) Text(stringResource(R.string.people_not_finished), style = MaterialTheme.typography.bodySmall, color = StatusWarn)
                        }
                    }
                }
            }
            var naming by remember { mutableStateOf(false) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (People.canAdd(prefs)) androidx.compose.material3.Button(
                    { go("pin") }, Modifier.weight(1f).heightIn(min = 56.dp),
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(pillColor(), androidx.compose.ui.graphics.Color.White),
                ) { Text(stringResource(R.string.people_add), style = MaterialTheme.typography.titleMedium) }
                androidx.compose.material3.OutlinedButton({ naming = true }, Modifier.weight(1f).heightIn(min = 56.dp)) { Text(stringResource(R.string.circle_new), style = MaterialTheme.typography.titleMedium) }
            }
            if (!People.canAdd(prefs)) Text(stringResource(R.string.people_max, People.MAX), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (naming) NewCircleDialog(prefs, { naming = false }) { tick2++ }
        }
    }
}

private fun circleIcon(id: String) = when (id) {
    "partner" -> LineIcons.heart
    "family" -> LineIcons.home
    else -> LineIcons.people
}

@Composable
private fun CirclePage(prefs: SharedPreferences, id: String, close: () -> Unit, openPerson: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var c by remember { mutableStateOf(People.circles(prefs, cover = true).first { it.id == id }) }
    val members = remember { Covert.shown(prefs).filter { People.circle(it, cover = true).id == id } } // as shown (duress-R)
    val really = remember { People.confirmed(prefs).filter { People.circle(it).id == id } } // who really is in it
    var pending by remember { mutableStateOf<Int?>(null) } // a change waiting for the PIN
    var pendingPrec by remember { mutableStateOf<Int?>(null) } // a precision change waiting for the PIN (M17)
    val apply = { share: Int, duress: Boolean, keep: Boolean ->
        val away = c.share and share.inv() != 0
        People.setShare(prefs, id, share, keep) // duress-R: the duress PIN only looks like it takes anything away
        c = People.circles(prefs, cover = true).first { it.id == id }
        scope.launch { announce(context, really, duress, away) }
        SyncService.start(context, fromBackground = false) // a route switch changes the location rhythm
    }
    val applyPrec = { prec: Int, duress: Boolean, keep: Boolean ->
        val away = prec > c.prec // less exact takes something away
        People.setPrec(prefs, id, prec, keep) // as [apply]: no PIN while someone hidden is in it only looks changed
        c = People.circles(prefs, cover = true).first { it.id == id }
        scope.launch { announce(context, really, duress, away) } // their phones show "area" honestly from now on
    }
    BackHandler(onBack = { if (pending != null) pending = null else if (pendingPrec != null) pendingPrec = null else close() })
    pending?.let { share ->
        PinEntry(prefs, onBack = { pending = null }, title = stringResource(R.string.pin_change_gets, c.name.str()), red = false) { duress ->
            apply(share, duress, duress)
            pending = null
        }
        return
    }
    pendingPrec?.let { prec ->
        PinEntry(prefs, onBack = { pendingPrec = null }, title = stringResource(R.string.pin_change_gets, c.name.str()), red = false) { duress ->
            applyPrec(prec, duress, duress)
            pendingPrec = null
        }
        return
    }
    Page(c.name.str(), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PageIntro(if (members.isEmpty()) stringResource(R.string.circle_empty) else pluralStringResource(R.plurals.circle_members, members.size, People.names(members).str()), how = listOf(stringResource(R.string.circle_how)))
            SectionTitle(stringResource(R.string.circle_people))
            Block {
                if (members.isEmpty()) Text(stringResource(R.string.nobody_yet), Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                members.forEachIndexed { i, p ->
                    if (i > 0) BlockDivider()
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { if (Pairing.isConfirmed(p)) openPerson(p.id) }.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SmallAvatar(p, 40)
                        Text(People.name(p), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
                    }
                }
            }
            val toggle: @Composable (Int, androidx.compose.ui.graphics.vector.ImageVector, Int, Int) -> Unit = { bit, icon, title, text ->
                BlockRow(icon, stringResource(title), stringResource(text), trailing = {
                    AccentSwitch(c.share and bit != 0, { on ->
                        val share = if (on) c.share or bit else c.share and bit.inv()
                        // Taking anything away from people (or turning live view on) needs the PIN, like Pause.
                        if (members.isNotEmpty() && People.needsPin(c.share, share)) pending = share else apply(share, false, really.isNotEmpty())
                    })
                })
            }
            SectionTitle(stringResource(R.string.circle_sec_checkins))
            Block { toggle(People.CHECKINS, LineIcons.clock, R.string.circle_checkins, R.string.circle_checkins_text) }
            // How exact your spot is in their check-ins (M17). Any change needs the PIN once someone is in the circle.
            SectionTitle(stringResource(R.string.circle_prec))
            Block {
                listOf(
                    Triple(Fuzzy.EXACT, R.string.prec_exact, R.string.prec_exact_text) to LineIcons.pin,
                    Triple(Fuzzy.AREA, R.string.prec_area, R.string.prec_area_text) to LineIcons.target,
                    Triple(Fuzzy.WRONG, R.string.prec_wrong, R.string.prec_wrong_text) to LineIcons.shield,
                ).forEachIndexed { i, (t, icon) ->
                    val (prec, title, text) = t
                    if (i > 0) BlockDivider()
                    RadioBlockRow(icon, stringResource(title), stringResource(text), c.prec == prec) {
                        if (c.prec != prec) { if (members.isEmpty()) applyPrec(prec, false, really.isNotEmpty()) else pendingPrec = prec }
                    }
                }
            }
            Text(
                stringResource(R.string.prec_note) +
                    if (c.prec != Fuzzy.EXACT && c.share and (People.LIVE or People.ROUTE) != 0) " " + stringResource(R.string.prec_note_live) else "",
                Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SectionTitle(stringResource(R.string.circle_sec_emergency))
            Block {
                toggle(People.SOS, LineIcons.sos, R.string.share_sos, R.string.circle_sos_text)
                BlockDivider()
                toggle(People.ALERTS, LineIcons.bell, R.string.share_alerts, R.string.circle_alerts_text)
            }
            SectionTitle(stringResource(R.string.circle_sec_where))
            Text(stringResource(R.string.circle_sec_where_line), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Block {
                toggle(People.LIVE, LineIcons.live, R.string.live_view, R.string.circle_live_text)
                BlockDivider()
                toggle(People.ROUTE, LineIcons.route, R.string.circle_route, R.string.circle_route_text)
                BlockDivider()
                toggle(People.PLACES, LineIcons.directions, R.string.share_places, R.string.circle_places_text)
            }
            if (members.isEmpty() && People.circles(prefs).size > 1) {
                SecondaryButton(stringResource(R.string.circle_delete), {
                    People.deleteCircle(prefs, id)
                    close()
                })
            }
        }
    }
}

@Composable
private fun PersonPage(p: PersonPrefs, close: () -> Unit, editShare: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = People.name(p)
    var circle by remember { mutableStateOf(People.circle(p, cover = true).id) }
    var removing by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf(false) } // what Remove will do, before the PIN
    var moving by remember { mutableStateOf<String?>(null) } // a circle change waiting for the PIN
    val move = { to: String, duress: Boolean, pinned: Boolean ->
        val from = People.circle(p) // where they really are (duress-R)
        val into = People.circles(p).firstOrNull { it.id == to }
        val away = into != null && (from.share and into.share.inv() != 0 || into.prec > from.prec)
        circle = to
        // The duress PIN only moves them on screen when that takes anything away; so does a move needing no PIN after one.
        People.move(p, to, keep = away && (duress || (!pinned && p.contains("circleShown"))))
        scope.launch { announce(context, listOf(p), duress, away) }
    }
    BackHandler(onBack = { if (removing) removing = false else if (moving != null) moving = null else close() })
    moving?.let { to ->
        PinEntry(People.main(p), onBack = { moving = null }, title = stringResource(R.string.pin_change_gets, name), red = false) { duress ->
            move(to, duress, true)
            moving = null
        }
        return
    }
    if (removing) {
        PinEntry(People.main(p), onBack = { removing = false }, title = stringResource(R.string.pin_remove, name), red = false) { duress ->
            removePerson(context, p, duress)
            close()
        }
        return
    }
    val s = remember { PartnerStatus.load(p) }
    Page(name, close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallAvatar(p, 56)
                Text(stringResource(R.string.in_circle, People.circles(p, cover = true).firstOrNull { it.id == circle }?.name?.str() ?: ""), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionTitle(stringResource(R.string.person_shares_with_you, name))
            OutlinedBlock {
                if (s.shares < 0) Text(stringResource(R.string.person_shares_old), Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else ShareChips(s.shares)
            }
            // What they get from you: the circle's switches, read-only here; the pill opens the circle to change them.
            SectionTitle(stringResource(R.string.person_you_share, name))
            OutlinedBlock {
                ShareChips(People.circles(p, cover = true).firstOrNull { it.id == circle }?.share ?: 0)
                Surface(
                    onClick = { editShare(circle) }, Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), shape = androidx.compose.foundation.shape.CircleShape, color = pillColor(),
                ) { Text(stringResource(R.string.person_edit_share), Modifier.padding(vertical = 14.dp), style = MaterialTheme.typography.titleSmall, color = androidx.compose.ui.graphics.Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
            }
            SectionTitle(stringResource(R.string.circle_fallback))
            CirclePicker(p, circle) { to ->
                val of = { id: String -> People.circles(p, cover = true).firstOrNull { it.id == id } }
                if (People.needsPin(of(circle)?.share ?: 0, of(to)?.share ?: 0, of(circle)?.prec ?: Fuzzy.EXACT, of(to)?.prec ?: Fuzzy.EXACT)) moving = to else move(to, false, false)
            }
            Block { SettingBlockRow(p, "textBackup", true, LineIcons.bubble, stringResource(R.string.backup_title), stringResource(R.string.backup_text, name)) }
            Text(stringResource(R.string.remove_hint, name), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // The quiet destructive row at the bottom.
            Surface(onClick = { askRemove = true }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cardColor()) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(LineIcons.trash, null, tint = StatusAlarm)
                    Text(stringResource(R.string.remove_person, name), style = MaterialTheme.typography.titleSmall, color = StatusAlarm)
                }
            }
            if (askRemove) {
                AlertDialog(
                    onDismissRequest = { askRemove = false },
                    title = { Text(stringResource(R.string.remove_ask, name)) },
                    text = {
                        Steps(
                            listOf(
                                stringResource(R.string.remove_1, name),
                                stringResource(R.string.remove_2, name),
                                stringResource(R.string.remove_3),
                                stringResource(R.string.remove_4),
                            ),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            askRemove = false
                            removing = true
                        }) { Text(stringResource(R.string.remove), color = StatusWarn) }
                    },
                    dismissButton = { TextButton(onClick = { askRemove = false }) { Text(stringResource(R.string.cancel)) } },
                )
            }
        }
    }
}

/** Add person, step 1: which circle. Step 2 is [AddPerson]. */
@Composable
private fun NewPerson(prefs: SharedPreferences, close: () -> Unit, next: (String) -> Unit) {
    // "family" may have been deleted: then the first one is really picked, instead of silently used by [People.circle].
    var circle by rememberSaveable { mutableStateOf(People.circles(prefs, cover = true).let { all -> all.firstOrNull { it.id == "family" } ?: all.first() }.id) }
    BackHandler(onBack = close)
    Page(stringResource(R.string.people_add), close) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.people_which_circle), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.people_which_circle_text), color = MaterialTheme.colorScheme.onSurfaceVariant)
            CirclePicker(prefs, circle) { circle = it }
            MainButton(stringResource(R.string.next), { next(People.add(prefs, circle).id) }, Modifier.fillMaxWidth())
        }
    }
}

/** Add person, step 2: swap codes and compare the 6 digits. Leaving before "Codes match" forgets them again. */
@Composable
private fun AddPerson(p: PersonPrefs, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val main = People.main(p)
    val flow = remember { PairFlow(p) }
    var phone by rememberSaveable { mutableStateOf(main.getString("myPhone", "") ?: "") }
    val myName = main.getString("name", "") ?: ""
    val leave = {
        if (!flow.confirmed) People.forget(p)
        close()
    }
    if (PairScanner(flow) { Pairing.ownCode(p, phone.filter { it.isDigit() || it == '+' }, myName.trim()) }) return
    BackHandler(onBack = leave)
    Page(stringResource(R.string.pair_with_them), leave) {
        Column(Modifier.weight(1f).scrollWithBar().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(R.string.pair_how),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PairingPanel(flow, myName, phone, {
                phone = it
                main.edit { putString("myPhone", it.filter { c -> c.isDigit() || c == '+' }) }
            }) {
                scope.launch {
                    announce(context, listOf(p)) // tells them what they get, and counts as a first check-in
                    RelayLink.start(context)
                }
            }
            if (flow.confirmed) MainButton(stringResource(R.string.done), close, Modifier.fillMaxWidth())
        }
    }
}

/** A switch with a title and a line under it, not tied to a pref (see [Setting] for that). */
@Composable
internal fun SwitchRow(title: String, text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CompositionLocalProvider(LocalRowName provides title) { AccentSwitch(on, onChange) }
    }
}

/** A block with a thin outline instead of a fill: the "who shares what" summaries. */
@Composable
private fun OutlinedBlock(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = androidx.compose.ui.graphics.Color.Transparent, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
        Column(Modifier.padding(top = 14.dp), content = content)
    }
}

/** One small icon circle with its word for every thing switched on in [share]. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ShareChips(share: Int) {
    val all = listOf(
        Triple(People.CHECKINS, LineIcons.clock, R.string.share_checkins), Triple(People.SOS, LineIcons.sos, R.string.share_sos),
        Triple(People.ALERTS, LineIcons.bell, R.string.share_alerts), Triple(People.LIVE, LineIcons.live, R.string.live_view),
        Triple(People.ROUTE, LineIcons.route, R.string.share_route), Triple(People.PLACES, LineIcons.directions, R.string.share_places),
    ).filter { share and it.first != 0 }
    if (all.isEmpty()) Text(stringResource(R.string.circle_gets_nothing), Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    else androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 14.dp).padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        all.forEach { (_, icon, title) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                IconCircle(icon, 40)
                Text(stringResource(title), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
