package app.safecircle

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.SharedPreferences
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * Always-on foreground service ("Sync active", deliberately neutral). Saves a high-accuracy location about every
 * 5 minutes (every 10 s from the SOS countdown on; an extra one every 5 min during night watch; none while paused),
 * runs the SOS countdown and repeats, night watch, and listens for the SOS shake, low battery and location off.
 * Fixes come from [Locate] (Play services' fused location, Android's own as fallback).
 */
class SyncService : Service() {
    // One coroutine step at a time, so the lastSaved check-and-set never races.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var stopUpdates: (() -> Unit)? = null
    private var every = 0L // the current location rhythm (ms)
    private var loopJob: Job? = null
    private val wake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "safecircle:sync").apply { setReferenceCounted(false) }
    }
    private val shake = ShakeDetector { onShake() }
    private val sensor = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) = shake.sample(e.values[0], e.values[1], e.values[2], e.timestamp / 1_000_000)
        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
    }
    private var shaking = false
    // The Shake SOS and Work mode tiles only change prefs: listen, and keep the reminder line up to date.
    @android.annotation.SuppressLint("MissingPermission")
    private val tiles = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != "shake" && key != "workMode" && key != "workUntil") return@OnSharedPreferenceChangeListener
        if (key != "shake") Siren.refresh(this)
        updateShake()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification()) }
    }
    private var stopLiveUpdates: (() -> Unit)? = null
    private var liveJob: Job? = null
    private val liveWake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "safecircle:live").apply { setReferenceCounted(false) }
    }

    // Airplane mode switched off: give the radio a moment to register, then send everything waiting.
    private val airplane = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra("state", true)) return
            scope.launch {
                delay(30_000)
                Db.get(this@SyncService).outbox().retryWaiting(System.currentTimeMillis())
                Sms.flush(this@SyncService)
            }
        }
    }

    // Android sends the current level when this registers, then every change.
    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            if (level >= 0 && LowBattery.matters(prefs(), level)) scope.launch { alert('B', "lowBattery") { p, n -> LowBattery.check(p, level, n) } }
        }
    }

    // Unlocking the phone is a sign of life for Inactivity (only the PIN answers a question already asked).
    private val unlock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = Inactive.activity(prefs(), System.currentTimeMillis())
    }

    private val locationSwitch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = checkLocationOff()
    }

    // Switching off (M23a): only a receiver registered by a running app hears it, and Android waits for it a few seconds.
    private val shutdown = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = runAsync { Shutdown.off(this@SyncService) }
    }

    // Calls mute alarm sounds; when the phone is back to normal, ring whatever arrived meanwhile.
    // ponytail: Android 12+ only (no permission needed); older phones still show the alert, silently.
    private val callListener by lazy {
        android.media.AudioManager.OnModeChangedListener { mode -> if (mode == android.media.AudioManager.MODE_NORMAL) Alerts.callEnded(this) }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(android.media.AudioManager::class.java).addOnModeChangedListener(ContextCompat.getMainExecutor(this), callListener)
        }
        ContextCompat.registerReceiver(
            this, airplane, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(this, battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(
            this, locationSwitch, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(this, unlock, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        val off = IntentFilter(Intent.ACTION_SHUTDOWN).apply { addAction("android.intent.action.QUICKBOOT_POWEROFF") } // lang-ok: some makers' own
        ContextCompat.registerReceiver(this, shutdown, off, ContextCompat.RECEIVER_NOT_EXPORTED)
        Shutdown.started(prefs(), Shutdown.bootCount(this))
        scope.launch { RelayLink.want.collect { if (viewers().isNotEmpty()) live() } }
        prefs().registerOnSharedPreferenceChangeListener(tiles)
        Alerts.ringUnseen(this)
    }

    /** Location switched off: one text with the last saved location, while texts can still go out. */
    private fun checkLocationOff() {
        val on = LocationManagerCompat.isLocationEnabled(getSystemService(LocationManager::class.java))
        scope.launch { alert('L', "locationOff") { p, n -> LocationOff.check(p, on, n) } }
    }

    /** Queues a one-off alert of [type] (battery and the best recent location) if [rule] says so, and sends it. */
    private suspend fun alert(type: Char, key: String, rule: (SharedPreferences, Long) -> Boolean) {
        Sos.step(this) { p, o, n, c -> rule(p, n) && Covert.alert(p, o, key, type, c.encode(), n) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { // Android restarted it by itself: the alarms may be gone (taking "Alarms & reminders" away drops them)
            CheckIns.schedule(this)
            Sos.schedule(this)
            Watch.schedule(this)
        }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
            )
            updateLocation()
            updateShake()
            watch()
            checkLocationOff()
            RelayLink.start(this)
            scope.launch { Sms.flush(this@SyncService) }
        } catch (_: Exception) {
            // Permission taken away, Android refusing a background foreground-service start (Android 12+), or no
            // such location provider. Stop rather than crash; the next app open restarts it.
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * Always high accuracy (overhaul v2: the spot people get must be exact, not a 1-2 km Wi-Fi/cell guess). SOS
     * countdown and fast phase: every 10 s (GPS warms up during the countdown, so the first SOS text has a real fix).
     * Sharing a route or on a journey: every 30 s. Otherwise every 5 min, which Play services serves from GPS when it
     * can get one and from Wi-Fi indoors.
     * ponytail: a route keeps GPS busy all day (a few % battery an hour); motion-gated fixes if that's too much.
     */
    @Synchronized private fun updateLocation() { // from the main thread and [scope]: two at once would leave one request running for good
        if (!scope.isActive) return // the service is gone
        val p = prefs()
        val now = System.currentTimeMillis()
        val want = when {
            Sos.armedAt(p) > 0 || Sos.fastPhase(p, now) -> SOS_INTERVAL_MS
            Route.active(p, now) || Journey.tracking(p) -> Route.EVERY_MS
            else -> INTERVAL_MS
        }
        if (stopUpdates != null && want == every) return
        stopUpdates?.invoke()
        stopUpdates = null
        every = want
        stopUpdates = Locate.updates(this, want) { loc -> scope.launch { save(loc) } }
    }

    private suspend fun save(loc: Location) {
        Sms.flush(this) // every delivery (~5 min), even a re-served fix on a still phone: sends anything waiting
        updateLocation() // a pause or a route switch changes the rhythm
        store(loc)
        publishTrail()
    }

    private suspend fun store(loc: Location) {
        val fix = Locate.save(this, loc) // null: paused, or a re-served old fix
        // A second clock for SOS repeats, after the save so a repeat carries this fix.
        if (Sos.repeating(prefs())) Sos.step(this) { pr, o, n, c -> Sos.update(pr, o, n, c) }
        fix?.let { Watch.onFix(this, it) }
    }

    /** Night watch's own clock: one high-accuracy location right now, saved like any other (gives up after a minute). */
    private fun fixNow() {
        scope.launch { Locate.fresh(this@SyncService, 60_000)?.let { save(it) } }
    }

    private fun updateShake() {
        val want = prefs().getBoolean("shake", true) && People.anySos(prefs())
        if (want == shaking) return
        val sm = getSystemService(SensorManager::class.java)
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        // ponytail: an ordinary (non-wake-up) sensor, so with the screen off it may only work while the phone is awake.
        if (want) sm.registerListener(sensor, acc, SensorManager.SENSOR_DELAY_GAME) else sm.unregisterListener(sensor)
        shaking = want
    }

    private fun onShake() {
        val prefs = prefs()
        if (Sos.armedAt(prefs) > 0 || Sos.shown(prefs) || !People.anySos(prefs)) return
        Sos.arm(prefs, System.currentTimeMillis())
        Alerts.countdown(this, true)
        Sos.schedule(this)
        watch()
    }

    private fun needsLoop(now: Long) = Sos.needsLoop(prefs(), now) || NightWatch.needsLoop(prefs(), now, ZoneId.systemDefault())

    /**
     * Runs while a countdown, the SOS fast phase or night watch needs it: vibrates every second of the countdown,
     * sends repeats when due, takes night watch's 5-minute fixes and escalates an unanswered "Are you OK?".
     * ponytail: the wake lock is held all night during night watch (a few % battery); an alarm-only clock would
     * sleep more but Android throttles those to about every 9 minutes.
     */
    @Synchronized private fun watch() {
        if (loopJob?.isActive == true || !needsLoop(System.currentTimeMillis())) return
        val job = scope.launch {
            try {
                var lastFix = 0L // elapsedRealtime, so clock changes don't matter
                while (needsLoop(System.currentTimeMillis())) {
                    wake.acquire(10 * 60_000L) // renewed every pass, so it can never stay held if this loop dies
                    if (Sos.armedAt(prefs()) > 0) buzz()
                    Sos.step(this@SyncService) { p, o, n, c ->
                        Sos.fireIfDue(p, o, n, c) || NightWatch.escalateIfDue(p, o, n, c) || Sos.update(p, o, n, c)
                    }
                    if (Sos.armedAt(prefs()) == 0L) Alerts.countdown(this@SyncService, false)
                    if (NightWatch.askedAt(prefs()) == 0L) Notes.ask(this@SyncService, false) // answered or escalated
                    val now = System.currentTimeMillis()
                    val t = SystemClock.elapsedRealtime()
                    if (NightWatch.watching(prefs(), now, ZoneId.systemDefault()) && (lastFix == 0L || t - lastFix >= INTERVAL_MS)) {
                        lastFix = t
                        fixNow()
                    }
                    updateLocation()
                    Sos.schedule(this@SyncService)
                    delay(
                        when {
                            Sos.armedAt(prefs()) > 0 -> 1000L
                            Sos.fastPhase(prefs(), now) || NightWatch.askedAt(prefs()) > 0 -> 15_000L
                            else -> 60_000L
                        },
                    )
                }
                updateLocation() // back to the battery-friendly rhythm
            } finally {
                if (wake.isHeld) wake.release()
                if (!isActive || Sos.armedAt(prefs()) == 0L) Alerts.countdown(this@SyncService, false)
            }
        }
        loopJob = job
        // An SOS armed while the loop was just ending found it still active and started none: look once more.
        job.invokeOnCompletion { if (it == null) watch() }
    }

    /**
     * Our trail (the last 30 minutes of saved fixes) goes to everyone who gets the route, and to whoever has our
     * live map open while we share with them; it's taken out of everyone else's room.
     */
    private suspend fun publishTrail() {
        val now = System.currentTimeMillis()
        val watching = viewers().filter { sharing(Live.share(it, now)) }.map { it.id }
        val to = People.confirmed(prefs()).filter { it.id in watching || Route.shares(it, now) }.map { it.id }.toSet()
        val points = if (to.isEmpty()) emptyList() else Locate.clean(Db.get(this).fixes().between(now - Trail.WINDOW_MS)).map { TrailPoint("", it.time / 1000, it.lat, it.lon) }
        RelayLink.sendTrail(to, Trail.body(points, Journey.field(prefs()) ?: ""))
    }

    /** The people whose live map of this phone is open right now. */
    private fun viewers() = RelayLink.want.value.filterValues { Live.current(it, Messages.now()) }.keys.map { People.get(prefs(), it) }

    private fun sharing(s: Live.Share) = s == Live.Share.YES || s == Live.Share.SILENT

    /**
     * Live view, sharing side: while someone's request is current, a high-accuracy fix every 2 s goes to their relay
     * room (never saved, never by SMS). Not sharing with them (switch or circle off, paused, Stop) sends the reason
     * once instead. One GPS request serves everyone watching.
     */
    private fun live() {
        if (liveJob?.isActive == true) return
        liveJob = scope.launch {
            val last = mutableMapOf<String, Pair<Live.Share, Live.Share>>()
            var noticed: List<String>? = null
            var trailFor = emptySet<String>()
            fun done(id: String) {
                RelayLink.endLive(id)
                People.get(prefs(), id).edit { remove("liveDeclined") } // Stop lasts until they close the map
                last.remove(id)
            }
            try {
                while (true) {
                    val viewers = viewers()
                    (last.keys - viewers.map { it.id }.toSet()).forEach(::done)
                    if (viewers.isEmpty()) {
                        publishTrail() // nobody watching: their copy goes (route people keep theirs)
                        trailFor = emptySet()
                        if (viewers().isEmpty()) break
                        continue // someone opened the map meanwhile, and [live] left them to this loop
                    }
                    liveWake.acquire(2 * 60_000L) // renewed every pass; requests lapse within 90 s anyway
                    val now = System.currentTimeMillis()
                    // What the phone shows is worked out as if there were no hidden SOS, so a duress PIN changes nothing.
                    // duress-R: never about a hidden person, and none while the relay only looks off (it would show it's on)
                    val notice = if (Covert.hidden(prefs(), "relay")) emptyList() else viewers.filter { !Covert.gone(it) && Live.notice(it, Live.share(it, now, cover = true)) }
                    if (notice.map { it.id } != noticed) {
                        LiveNote.show(this@SyncService, notice)
                        noticed = notice.map { it.id }
                    }
                    viewers.forEach { v ->
                        val s = Live.share(v, now)
                        val state = s to Live.share(v, now, cover = true)
                        if (last[v.id] == state) return@forEach
                        if (!sharing(s)) RelayLink.sendLive(v.id, CheckIn(battery()), s) // the reason, never a position
                        last[v.id] = state
                    }
                    if (viewers.any { sharing(Live.share(it, now)) }) startLive() else stopLive()
                    val shared = viewers.filter { sharing(Live.share(it, now)) }.map { it.id }.toSet()
                    if (shared != trailFor) { // someone new opened the map: they get the last 30 minutes at once
                        trailFor = shared
                        publishTrail()
                    }
                    delay(Live.FIX_EVERY_MS)
                }
            } finally {
                stopLive()
                LiveNote.show(this@SyncService, emptyList())
                last.keys.toList().forEach(::done)
                if (liveWake.isHeld) liveWake.release()
            }
        }
    }

    private fun startLive() {
        if (stopLiveUpdates != null) return
        runCatching {
            stopLiveUpdates = Locate.updates(this, Live.FIX_EVERY_MS) { loc ->
                val c = CheckIn(battery(), loc.latitude, loc.longitude, Locate.said(Locate.fix(loc).accuracy), loc.time / 1000)
                val now = System.currentTimeMillis()
                viewers().forEach { v -> Live.share(v, now).takeIf(::sharing)?.let { RelayLink.sendLive(v.id, c, it) } }
            }
        }
    }

    private fun stopLive() {
        stopLiveUpdates?.invoke()
        stopLiveUpdates = null
    }

    /** Strong, silent. Alarm usage so Android doesn't mute it for a background app. */
    private fun buzz() {
        val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        @Suppress("DEPRECATION")
        v.vibrate(VibrationEffect.createOneShot(500, 255), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }

    private fun notification(): Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.channel_sync)).setShowBadge(false).build()
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle(getString(R.string.sync_active))
            .setContentText(reminder(prefs()).joinToString(" · ") { it.get(this) }.ifEmpty { null })
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET) // hidden on the lock screen
            .build()
    }

    override fun onDestroy() {
        scope.cancel() // first: nothing below may be started again by a step still running
        if (Build.VERSION.SDK_INT >= 31) getSystemService(android.media.AudioManager::class.java).removeOnModeChangedListener(callListener)
        unregisterReceiver(airplane)
        unregisterReceiver(battery)
        unregisterReceiver(locationSwitch)
        unregisterReceiver(unlock)
        unregisterReceiver(shutdown)
        prefs().unregisterOnSharedPreferenceChangeListener(tiles)
        if (shaking) getSystemService(SensorManager::class.java).unregisterListener(sensor)
        if (wake.isHeld) wake.release()
        synchronized(this) { stopUpdates?.invoke() }
        stopLive()
        LiveNote.show(this, emptyList())
        if (liveWake.isHeld) liveWake.release()
        RelayLink.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        const val INTERVAL_MS = 5 * 60 * 1000L
        private const val SOS_INTERVAL_MS = 10 * 1000L
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL = "sync"

        /**
         * Starts the service if onboarding is done and precise location is allowed (approximate fixes are useless
         * for night watch). Safe to call repeatedly. From the background (boot), Android only allows a location
         * service with "Allow all the time", so that's required there.
         */
        fun start(context: Context, fromBackground: Boolean) {
            if (!context.prefs().getBoolean("onboarded", false)) return
            CheckIns.schedule(context) // check-ins and SOS repeats don't need location permission, so set them up first
            Sos.schedule(context)
            Watch.schedule(context)
            if (!has(context, Manifest.permission.ACCESS_FINE_LOCATION)) return
            // Alarms and receivers call this too: Android 14+ refuses a location service started from the background without "always".
            val bg = fromBackground || ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance >
                ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            if (bg && Build.VERSION.SDK_INT >= 29 && !has(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) return
            context.prefs().edit { putLong("serviceAsked", System.currentTimeMillis()) } // so Health doesn't flash "stopped" while it starts
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java)) }
        }

        fun stop(context: Context) = context.stopService(Intent(context, SyncService::class.java))

        /** What's switched away from normal, so it isn't forgotten: "Shake SOS off · Work mode until 18:00". */
        fun reminder(prefs: SharedPreferences): List<Txt> = listOfNotNull(
            txt(R.string.sync_shake_off).takeUnless { prefs.getBoolean("shake", true) },
            WorkMode.until(prefs).let { if (it > 0) txt(R.string.sync_work_until, clock(it)) else txt(R.string.sync_work_on) }.takeIf { WorkMode.on(prefs) },
        )

        fun has(context: Context, permission: String) =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}

/** Restarts the service after a reboot or an app update, and re-arms check-ins when the clock or time zone changes. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Back on (M23a): judged before the service starts and marks this boot as seen.
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Shutdown.afterBoot(context.prefs(), Shutdown.bootCount(context))?.let { runAsync { Shutdown.backOn(context, it) } }
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> SyncService.start(context, fromBackground = true)
        }
    }
}
