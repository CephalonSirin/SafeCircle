package app.safecircle

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

// ---- Rules (Android-free, unit-tested) ----

/** Everything the health check looks at, read from the phone once. Anything an old Android doesn't have counts as fine. */
data class HealthState(
    val paired: Boolean = true,
    val partner: Txt = txt(R.string.your_partner),
    val locationOn: Boolean = true,
    val preciseLocation: Boolean = true,
    val alwaysLocation: Boolean = true,
    val serviceRunning: Boolean = true,
    val sms: Boolean = true,
    val smsFail: Int? = null, // result code of the newest failed send; null = the last one worked
    val exactAlarms: Boolean = true,
    val batteryFree: Boolean = true,
    val permsKept: Boolean = true,
    val notifications: Boolean = true,
    val alertChannels: Boolean = true, // none of the alert channels (SOS alarm, partner alerts, checks) is blocked
    val fullScreen: Boolean = true,
    val hiddenGaveUp: Boolean = false,
    val partnerClockOff: Boolean = false,
    val clockPerson: String? = null, // whose texts are dropped for the clock, when there are several people
    val backgroundOk: Boolean = true, // not "Restricted" in the app's battery settings (Android's background restriction)
    val sleptFrom: Long = 0, // check-ins stopped from then (unix ms) until the app was opened again; 0 = no recent gap
    val playServices: Boolean = true, // Google Play services can give location fixes
    val relayDown: Boolean = false, // the internet relay has been disconnected for a while
)

enum class FixAction { NOTIFICATIONS, DATE, APP_SETTINGS, BATTERY, AUTO_REVOKE, EXACT_ALARMS, FULL_SCREEN, LOCATION, RESTART, PEOPLE, SLEEP, PLAY_SERVICES, NETWORK }

class Problem(val title: Txt, val text: Txt, val fix: FixAction, val button: Txt)

object Health {
    /** Most serious first. Empty = all good. Before onboarding is finished nothing is checked. */
    fun check(s: HealthState): List<Problem> = buildList {
        val appSettings = txt(R.string.health_open_app_settings)
        val allow = txt(R.string.health_allow)
        if (!s.paired) add(Problem(txt(R.string.health_nobody), txt(R.string.health_nobody_text), FixAction.PEOPLE, txt(R.string.health_add_someone)))
        if (!s.locationOn) add(Problem(txt(R.string.health_location_off), txt(R.string.health_location_off_text, s.partner), FixAction.LOCATION, txt(R.string.health_location_off_button)))
        if (!s.preciseLocation) add(Problem(txt(R.string.health_precise_off), txt(R.string.health_precise_off_text), FixAction.APP_SETTINGS, appSettings))
        else if (!s.alwaysLocation) {
            add(Problem(txt(R.string.health_always_off), txt(R.string.health_always_off_text), FixAction.APP_SETTINGS, appSettings))
        }
        if (s.preciseLocation && !s.serviceRunning) {
            add(Problem(txt(R.string.health_service_stopped), txt(R.string.health_service_stopped_text), FixAction.RESTART, txt(R.string.health_restart)))
        }
        if (!s.sms) add(Problem(txt(R.string.health_sms_off), txt(R.string.health_sms_off_text), FixAction.APP_SETTINGS, appSettings))
        else if (s.smsFail != null && s.paired) add(Problem(txt(R.string.health_sms_failing), smsReason(s.smsFail), FixAction.APP_SETTINGS, appSettings))
        if (!s.exactAlarms) add(Problem(txt(R.string.health_alarms_off), txt(R.string.health_alarms_off_text, s.partner), FixAction.EXACT_ALARMS, allow))
        if (!s.backgroundOk) add(Problem(txt(R.string.health_restricted), txt(R.string.health_restricted_text), FixAction.APP_SETTINGS, appSettings))
        if (s.sleptFrom > 0) add(Problem(txt(R.string.health_slept), txt(R.string.health_slept_text, clockDay(s.sleptFrom)), FixAction.SLEEP, appSettings))
        if (!s.batteryFree) add(Problem(txt(R.string.health_battery), txt(R.string.health_battery_text), FixAction.BATTERY, allow))
        if (!s.permsKept) add(Problem(txt(R.string.health_perms), txt(R.string.health_perms_text), FixAction.AUTO_REVOKE, txt(R.string.health_open)))
        if (!s.notifications) add(Problem(txt(R.string.health_notes_off), txt(R.string.health_notes_off_text), FixAction.NOTIFICATIONS, txt(R.string.health_open_notifications)))
        else if (!s.alertChannels) add(Problem(txt(R.string.health_channel_off), txt(R.string.health_channel_off_text), FixAction.NOTIFICATIONS, txt(R.string.health_open_notifications)))
        if (!s.fullScreen) add(Problem(txt(R.string.health_full_screen), txt(R.string.health_full_screen_text), FixAction.FULL_SCREEN, allow))
        if (s.partnerClockOff) add(Problem(txt(R.string.health_clock, s.clockPerson ?: s.partner), txt(R.string.health_clock_text), FixAction.DATE, txt(R.string.health_open_date)))
        if (s.hiddenGaveUp) add(Problem(txt(R.string.health_quiet_failed), txt(R.string.health_quiet_failed_text), FixAction.APP_SETTINGS, appSettings))
        if (!s.playServices) add(Problem(txt(R.string.health_play), txt(R.string.health_play_text), FixAction.PLAY_SERVICES, txt(R.string.health_open)))
        if (s.relayDown && s.paired) add(Problem(txt(R.string.health_relay), txt(R.string.health_relay_text), FixAction.NETWORK, txt(R.string.health_open_network)))
    }

    /** Check-ins run hourly whatever else is going on (paused, SOS), so a gap this long means Android stopped the app. */
    const val SLEPT_MS = 2 * CheckIns.INTERVAL_MS + 15 * 60_000L
    const val SLEPT_SHOWN_MS = 24 * 3600_000L // how long "was stopped" stays up, unless its button is tapped
    const val RELAY_DOWN_MS = 15 * 60_000L

    /**
     * The start of a gap in check-ins to remember, or null: [lastCheckIn] (unix ms, written by every hourly check-in) is
     * more than [SLEPT_MS] old while someone is paired, and it isn't the gap already on record ([known]).
     */
    fun newGap(lastCheckIn: Long, now: Long, paired: Boolean, known: Long) =
        lastCheckIn.takeIf { paired && it > 0 && now - it > SLEPT_MS && it != known }

    /** The recorded gap's start while it should still show: [seen] is when it was found. */
    fun slept(from: Long, seen: Long, now: Long) = from.takeIf { it > 0 && now - seen in 0 until SLEPT_SHOWN_MS } ?: 0L

    /**
     * The relay counts as down once it has been disconnected for [RELAY_DOWN_MS] while it should be up. [since] is the
     * later of its last connect/disconnect and this process's start (nothing earlier is known).
     */
    fun relayDown(enabled: Boolean, paired: Boolean, connected: Boolean, since: Long, now: Long) =
        enabled && paired && !connected && now - since >= RELAY_DOWN_MS

    /** Plain words for the result code Android gave a failed send (SmsManager.RESULT_*), -1 = it threw. */
    fun smsReason(code: Int) = when (code) {
        -1 -> txt(R.string.health_sms_why_blocked)
        2 -> txt(R.string.health_sms_why_radio)
        4 -> txt(R.string.health_sms_why_signal)
        5 -> txt(R.string.health_sms_why_limit)
        else -> txt(R.string.health_sms_why_other, code)
    }

    /** A send failure counts once it has gone on for 30 minutes without a single success (shorter is just a blip), at once during your SOS. */
    fun lastingFailure(code: Int, since: Long, now: Long, sos: Boolean = false): Int? = code.takeIf { since > 0 && (sos || now - since >= 30 * 60_000L) }

    // ---- Android glue ----

    fun read(context: Context): HealthState {
        val p = context.prefs()
        val onboarded = p.getBoolean("onboarded", false)
        if (!onboarded) return HealthState()
        val has = { perm: String -> SyncService.has(context, perm) }
        val now = System.currentTimeMillis()
        val channels = NotificationManagerCompat.from(context)
        val people = Covert.shown(p) // duress-R: a person removed with the duress PIN never shows
        val clock = people.firstOrNull { it.getLong("partnerClockOff", 0) > 0 }
        // A check-in gap found now (the app was just opened after Android stopped it) stays on record for a day.
        newGap(p.getLong("lastCheckIn", 0), now, people.isNotEmpty(), p.getLong("sleptFrom", 0))?.let { from ->
            p.edit { putLong("sleptFrom", from).putLong("sleptSeen", now) }
        }
        val processStart = now - (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
        return HealthState(
            paired = people.isNotEmpty(),
            partner = People.names(people),
            locationOn = LocationManagerCompat.isLocationEnabled(context.getSystemService(android.location.LocationManager::class.java)),
            preciseLocation = has(Manifest.permission.ACCESS_FINE_LOCATION),
            alwaysLocation = Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            serviceRunning = now - p.getLong("serviceAsked", 0) < 15_000 || serviceRunning(context), // just asked to start: give it a moment
            sms = has(Manifest.permission.SEND_SMS) && has(Manifest.permission.RECEIVE_SMS),
            smsFail = lastingFailure(p.getInt("smsFail", -1), p.getLong("smsFailSince", 0), now, Sos.shown(p)),
            exactAlarms = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms(),
            batteryFree = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            permsKept = Build.VERSION.SDK_INT < 30 || context.packageManager.isAutoRevokeWhitelisted,
            notifications = channels.areNotificationsEnabled(),
            alertChannels = listOf(Alerts.ALARM, Alerts.PARTNER, Alerts.CHECKS).none { channels.getNotificationChannelCompat(it)?.importance == NotificationManagerCompat.IMPORTANCE_NONE },
            fullScreen = Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent(),
            hiddenGaveUp = p.getBoolean("hideTexts", true) && people.any { !Outbox.hidden(it) },
            partnerClockOff = clock != null,
            clockPerson = clock?.let { People.name(it) },
            backgroundOk = Build.VERSION.SDK_INT < 28 || !context.getSystemService(ActivityManager::class.java).isBackgroundRestricted,
            sleptFrom = slept(p.getLong("sleptFrom", 0), p.getLong("sleptSeen", 0), now),
            playServices = runCatching {
                GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
            }.getOrDefault(false),
            relayDown = relayDown(Covert.looksOn(p, "relay", true), people.isNotEmpty(), RelayLink.connected, maxOf(p.getLong("relayChangedAt", 0), processStart), now),
        )
    }

    fun problems(context: Context) = check(read(context))

    /** ponytail: getRunningServices is deprecated but still reports this app's own services, which is all we ask. */
    @Suppress("DEPRECATION")
    private fun serviceRunning(context: Context) =
        context.getSystemService(ActivityManager::class.java).getRunningServices(100).any { it.service.className == SyncService::class.java.name }

    fun open(context: Context, fix: FixAction) {
        val pkg = Uri.parse("package:${context.packageName}")
        val intent = when (fix) {
            FixAction.APP_SETTINGS -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
            FixAction.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            FixAction.AUTO_REVOKE -> Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS, pkg)
            FixAction.EXACT_ALARMS -> Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)
            FixAction.FULL_SCREEN -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg)
            FixAction.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            FixAction.DATE -> Intent(Settings.ACTION_DATE_SETTINGS)
            FixAction.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            FixAction.RESTART -> return SyncService.start(context, fromBackground = false)
            FixAction.SLEEP -> {
                context.prefs().edit { remove("sleptSeen") } // seen to: it goes until the next gap
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
            }
            FixAction.PLAY_SERVICES -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${GoogleApiAvailability.GOOGLE_PLAY_SERVICES_PACKAGE}"))
            FixAction.NETWORK -> Intent(Settings.ACTION_WIRELESS_SETTINGS)
            FixAction.PEOPLE -> return // the screen showing it opens People (it owns the navigation)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } }
    }
}

// ---- Screen (the Health tab in Settings) ----

@Composable
fun HealthTab(onPeople: () -> Unit = {}) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { // back from an Android settings page: look again
        tick++
        onPauseOrDispose { }
    }
    // Calls into Android: off the main thread.
    val state by produceState<HealthState?>(null, tick) { value = withContext(Dispatchers.IO) { Health.read(context) }.also { lastProblems = Health.check(it) } }
    val s = state ?: return
    val problems = Health.check(s)
    val st = LocalStatus.current
    val good = problems.isEmpty()
    Block {
        BlockRow(
            if (good) LineIcons.shield else LineIcons.sos,
            if (good) stringResource(R.string.health_all_good) else pluralStringResource(R.plurals.health_fix_count, problems.size, problems.size),
            stringResource(R.string.health_checked),
            iconBg = if (good) st.okBg else st.warnBg, iconTint = if (good) st.ok else st.warn,
        )
    }
    if (problems.isNotEmpty()) {
        SectionTitle(stringResource(R.string.health_needs_fixing))
        Block {
            problems.forEachIndexed { i, p ->
                if (i > 0) BlockDivider()
                BlockRow(
                    fixIcon(p.fix), p.title.str(), p.text.str(), iconBg = st.warnBg, iconTint = st.warn,
                    trailing = {
                        FixPill(stringResource(R.string.health_fix)) {
                            if (p.fix == FixAction.PEOPLE) onPeople() else Health.open(context, p.fix)
                            if (p.fix == FixAction.RESTART) tick++
                        }
                    },
                )
            }
        }
    }
    val passed = listOf(
        Triple(R.string.health_row_location, LineIcons.pin, s.locationOn && s.preciseLocation && s.alwaysLocation && s.serviceRunning && s.playServices),
        Triple(R.string.health_row_battery, LineIcons.battery, s.batteryFree && s.backgroundOk && s.permsKept && s.sleptFrom == 0L),
        Triple(R.string.health_row_texts, LineIcons.bubble, s.sms && s.smsFail == null && !s.hiddenGaveUp),
        Triple(R.string.health_row_clock, LineIcons.clock, !s.partnerClockOff),
    ).filter { it.third }
    if (passed.isNotEmpty()) {
        SectionTitle(stringResource(R.string.health_working))
        Block {
            passed.forEachIndexed { i, (title, icon, _) ->
                if (i > 0) BlockDivider()
                BlockRow(icon, stringResource(title), "", trailing = { Icon(Icons.Filled.CheckCircle, null, tint = st.ok) })
            }
        }
    }
    SecondaryButton(stringResource(R.string.health_check_again), { tick++ }, Modifier.fillMaxWidth())
}

private fun fixIcon(fix: FixAction) = when (fix) {
    FixAction.LOCATION -> LineIcons.pin
    FixAction.NOTIFICATIONS -> LineIcons.bell
    FixAction.DATE, FixAction.EXACT_ALARMS -> LineIcons.clock
    FixAction.BATTERY, FixAction.AUTO_REVOKE, FixAction.SLEEP -> LineIcons.battery
    FixAction.FULL_SCREEN -> LineIcons.phone
    FixAction.RESTART -> LineIcons.power
    FixAction.PEOPLE -> LineIcons.people
    FixAction.PLAY_SERVICES -> LineIcons.grid
    FixAction.NETWORK -> LineIcons.cloud
    FixAction.APP_SETTINGS -> LineIcons.sliders
}
