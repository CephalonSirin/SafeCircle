package app.safecircle

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import android.os.CancellationSignal
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

// ---- Rules (Android-free, unit-tested in OverhaulLocationTest) ----

/**
 * Where this phone is (overhaul v2). Google Play services' fused location when the phone has it (GPS, Wi-Fi and cell
 * together, the most exact fixes), else Android's own fused provider or GPS. Play services is used for fixes on this
 * phone only: nothing is uploaded, no account, no analytics.
 */
object Locate {
    const val GOOD_M = 100f // a fix this exact or better is good enough for trails and "where"
    const val SPEED_MPS = 1.5f // walking pace: how fast an older fix may have drifted from where they are now
    const val UNKNOWN_M = 5_000f // a fix without an accuracy counts as this rough
    const val WINDOW_MS = 10 * 60_000L // choose among the fixes of the last 10 minutes before the newest
    const val SOS_WINDOW_MS = 60_000L // during an SOS: only the last minute (they may be in a car; a 3-min-old fix can be km off)
    const val CANDIDATES = 40 // saved fixes looked at (an SOS saves one every 10 s)
    const val STALE_MS = 2 * 60_000L // older than this, or rougher than GOOD_M: try for a fresh fix before a send
    const val RETRY_MS = 2 * 60_000L // ... but at most this often (an indoor phone may never get one)
    const val WAIT_MS = 15_000L // how long a send waits for a fresh fix
    const val MAX_AGE_MS = 10_000L // a fix Play services already has, at most this old, counts as fresh

    /** How far off [accuracy] (metres, < 0 unknown) taken [ageMs] before another fix could be from where they are then. */
    fun error(accuracy: Float, ageMs: Long) = (if (accuracy < 0) UNKNOWN_M else accuracy) + ageMs.coerceAtLeast(0) / 1000f * SPEED_MPS

    /**
     * The fix to send: of those taken up to [WINDOW_MS] before the newest, the one likely closest to where the phone was
     * at the newest one's time (accuracy plus drift at walking pace; the newer wins a tie). A 12 m GPS fix from 3 min
     * ago (282 m) beats a 1.5 km cell fix from now; a 30 m fix from now beats a 5 m one from 2 min ago (185 m). Its own
     * time goes with it, so the other phone sees how old it is. Null only when [fixes] is empty: the only fix is never hidden.
     */
    fun pick(fixes: List<Fix>, window: Long = WINDOW_MS): Fix? {
        val newest = fixes.maxOfOrNull { it.time } ?: return null
        return fixes.filter { newest - it.time <= window }.sortedByDescending { it.time }.minBy { error(it.accuracy, newest - it.time) }
    }

    fun good(accuracy: Float) = accuracy in 0f..GOOD_M

    /** Trail points: only good fixes (a trail point carries no accuracy, so a rough one would be drawn as exact). */
    fun clean(fixes: List<Fix>) = fixes.filter { good(it.accuracy) }

    /** Before a send: worth waiting for a fresh fix ([best] = [pick] of the saved ones), unless one was tried at [lastTry]. */
    fun wantFresh(best: Fix?, now: Long, lastTry: Long) =
        now - lastTry !in 0 until RETRY_MS && (best == null || now - best.time > STALE_MS || !good(best.accuracy))

    /**
     * A fix's accuracy as a text says it: whole metres, -1 unknown. A real fix never says exactly [Fuzzy.AREA_M], the
     * mark of a spot the sender chose to send as an area, so the other phone can't mistake one for the other.
     */
    fun said(accuracy: Float): Int {
        if (accuracy < 0) return -1
        val m = accuracy.roundToInt().coerceIn(0, 99_999)
        return if (m == Fuzzy.AREA_M) m + 1 else m
    }

    fun fix(loc: Location) = Fix(time = loc.time, lat = loc.latitude, lon = loc.longitude, accuracy = if (loc.hasAccuracy()) loc.accuracy else -1f)

    // ---- Android glue ----

    @Volatile private var lastTry = 0L

    fun play(context: Context) = runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(false)

    /** The fused provider (Android 12+) or GPS, for phones without Play services. */
    private fun LocationManager.best(): String =
        if (Build.VERSION.SDK_INT >= 31 && hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER

    /**
     * A high-accuracy fix about every [everyMs], delivered on the main thread to [onFix], until the returned stop is
     * called. It waits for an accurate first fix rather than handing out a rough one. Throws without location permission.
     */
    @SuppressLint("MissingPermission")
    fun updates(context: Context, everyMs: Long, onFix: (Location) -> Unit): () -> Unit {
        val main = ContextCompat.getMainExecutor(context)
        if (play(context)) {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, everyMs)
                .setMinUpdateIntervalMillis(everyMs).setGranularity(Granularity.GRANULARITY_FINE).setWaitForAccurateLocation(true).build()
            val cb = object : LocationCallback() {
                override fun onLocationResult(r: LocationResult) = r.locations.forEach(onFix)
            }
            client.requestLocationUpdates(request, main, cb)
            return { client.removeLocationUpdates(cb) }
        }
        val lm = context.getSystemService(LocationManager::class.java)
        val request = LocationRequestCompat.Builder(everyMs)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(everyMs).build()
        val l = LocationListenerCompat { onFix(it) }
        LocationManagerCompat.requestLocationUpdates(lm, lm.best(), request, main, l)
        return { lm.removeUpdates(l) }
    }

    /** The newest position any app on the phone knows (instant, maybe old), or null. */
    @SuppressLint("MissingPermission")
    suspend fun lastKnown(context: Context): Location? = runCatching {
        if (play(context)) LocationServices.getFusedLocationProviderClient(context).lastLocation.await()
        else context.getSystemService(LocationManager::class.java).let { lm ->
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        }
    }.getOrNull()

    /** One high-accuracy fix taken now (or one Play services got in the last 10 s), or null within [waitMs]. */
    @SuppressLint("MissingPermission")
    suspend fun fresh(context: Context, waitMs: Long = WAIT_MS): Location? = runCatching {
        val lm = context.getSystemService(LocationManager::class.java)
        if (!LocationManagerCompat.isLocationEnabled(lm)) return null
        withTimeoutOrNull(waitMs) {
            if (play(context)) {
                val cancel = CancellationTokenSource()
                val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                    .setGranularity(Granularity.GRANULARITY_FINE).setMaxUpdateAgeMillis(MAX_AGE_MS).setDurationMillis(waitMs).build()
                try {
                    LocationServices.getFusedLocationProviderClient(context).getCurrentLocation(request, cancel.token).await()
                } finally {
                    cancel.cancel()
                }
            } else suspendCancellableCoroutine { c ->
                val signal = CancellationSignal()
                c.invokeOnCancellation { signal.cancel() }
                LocationManagerCompat.getCurrentLocation(lm, lm.best(), signal, ContextCompat.getMainExecutor(context)) { c.resume(it) }
            }
        }
    }.getOrNull()

    /** Saves [loc] unless paused or not newer than the newest saved fix (providers re-serve the same fix). The saved fix, or null. */
    suspend fun save(context: Context, loc: Location): Fix? {
        val p = context.prefs()
        if (Pause.silent(p, System.currentTimeMillis()) && !Sos.active(p) && Sos.armedAt(p) == 0L) return null // paused: nothing saved; an SOS or its countdown always is
        val dao = Db.get(context).fixes()
        if (!Retention.isNew(loc.time, dao.latest(1, Retention.ahead(System.currentTimeMillis(), loc.time)).firstOrNull()?.time ?: 0L)) return null
        val fix = fix(loc)
        dao.insert(fix)
        dao.deleteBefore(Retention.cutoff(System.currentTimeMillis()))
        return fix
    }

    /** The best saved fix to send now ([pick]). */
    suspend fun best(context: Context) =
        pick(Db.get(context).fixes().latest(CANDIDATES, Retention.ahead(System.currentTimeMillis())), if (Sos.active(context.prefs())) SOS_WINDOW_MS else WINDOW_MS)

    /**
     * Before a calm send (check-in, alert): if the saved fixes are old or rough, wait up to [WAIT_MS] for a fresh
     * high-accuracy one and save it, so the text carries it. Never inside the SOS lock: call it before [Sos.step].
     */
    suspend fun freshen(context: Context) {
        val now = System.currentTimeMillis()
        val p = context.prefs()
        if (Pause.silent(p, now) && !Sos.active(p)) return // paused: the check-in carries no spot, and the fix would be dropped
        if (!wantFresh(best(context), now, lastTry)) return
        lastTry = now
        fresh(context)?.let { save(context, it) }
    }
}
