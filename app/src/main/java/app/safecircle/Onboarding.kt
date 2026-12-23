package app.safecircle

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import android.Manifest
import android.app.AlarmManager
import android.content.SharedPreferences
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val STEPS = 7

/** The PIN page is done: a valid PIN typed twice, and a different valid duress PIN typed twice if one is wanted. */
internal fun pinsOk(pin: String, pin2: String, withDuress: Boolean, duress: String, duress2: String) =
    Pins.isValid(pin) && pin == pin2 && (!withDuress || (Pins.isValid(duress) && pin != duress && duress == duress2))

@Composable
fun Onboarding(prefs: SharedPreferences, onDone: (name: String, pin: String, duress: String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf(prefs.getString("myPhone", "") ?: "") }
    var nightStart by rememberSaveable { mutableIntStateOf(NightWindow.load(prefs).start) }
    var nightEnd by rememberSaveable { mutableIntStateOf(NightWindow.load(prefs).end) }
    // PINs deliberately use plain remember, so they never land in the saved-instance-state bundle.
    var pin by remember { mutableStateOf("") }
    var duress by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") } // typed twice: a typo here would lock you out of your own SOS
    var duress2 by remember { mutableStateOf("") }
    var withDuress by rememberSaveable { mutableStateOf(false) } // the duress PIN is optional: "Set it now" or later in Settings
    var photoAt by remember { mutableLongStateOf(prefs.getLong("photoAt", 0)) }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val jpeg = Photos.make(context, uri)
            if (jpeg != null) {
                Photos.setMine(context, jpeg)
                photoAt = prefs.getLong("photoAt", 0)
            } else withContext(Dispatchers.Main) { android.widget.Toast.makeText(context, txt(R.string.photo_failed).get(context), android.widget.Toast.LENGTH_LONG).show() }
        }
    }
    var saving by remember { mutableStateOf(false) }
    val first = remember { People.get(prefs, "") } // the first person keeps the plain keys
    val flow = remember { PairFlow(first) }
    var circle by rememberSaveable { mutableStateOf(People.circle(first).id) }
    val myPhone = phone.filter { it.isDigit() || it == '+' }
    // Bumped whenever permissions may have changed (dialog result, or back from Android's settings pages).
    var permTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        permTick++
        onPauseOrDispose { }
    }
    val askMany = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permTick++ }
    val askOne = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }

    if (PairScanner(flow) { Pairing.ownCode(first, myPhone, name.trim()) }) return

    BackHandler(enabled = step > 0) { step-- }

    val pinsDone = pinsOk(pin, pin2, withDuress, duress, duress2)
    val canNext = when (step) {
        0 -> name.isNotBlank()
        1 -> flow.confirmed
        5 -> pinsDone
        else -> true
    }

    val stepLabel = stringResource(R.string.setup_step, step + 1, STEPS)
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(24.dp)) {
        Row(Modifier.fillMaxWidth().semantics { contentDescription = stepLabel }, horizontalArrangement = Arrangement.Center) {
            // Progress: done steps filled, the current one stretched into a short bar.
            repeat(STEPS) { i ->
                val w by animateDpAsState(if (i == step) 24.dp else 8.dp, tween(300, easing = EaseOut), label = "dotW")
                val c by animateColorAsState(
                    if (i <= step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, tween(300), label = "dotC",
                )
                Box(Modifier.padding(3.dp).size(width = w, height = 8.dp).background(c, CircleShape))
            }
        }
        Swap(step, { it }, Modifier.weight(1f)) { shown ->
        Column(
            Modifier.fillMaxSize().scrollWithBar().padding(vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (shown) {
                0 -> Page(stringResource(R.string.setup_name), stringResource(R.string.setup_name_text)) {
                    LanguageChips()
                    OutlinedTextField(
                        name, { v -> name = v.filterNot { it.isISOControl() }.take(40) }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.setup_your_name)) }, singleLine = true,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
                        Avatar(name, MaterialTheme.colorScheme.primary, 72.dp, rememberPhoto(Photos.mine(context), photoAt))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SecondaryButton(stringResource(if (photoAt == 0L) R.string.photo_add else R.string.setup_change_picture), {
                                pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            })
                            Text(stringResource(R.string.setup_picture_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                1 -> Page(
                    stringResource(R.string.setup_pair),
                    stringResource(R.string.setup_pair_text),
                ) {
                    Text(stringResource(R.string.setup_their_circle), style = MaterialTheme.typography.titleMedium)
                    CirclePicker(prefs, circle) {
                        circle = it
                        first.edit { putString("circle", it) }
                    }
                    PairingPanel(flow, name, phone, {
                        phone = it
                        prefs.edit { putString("myPhone", it.filter { c -> c.isDigit() || c == '+' }) }
                    }) {}
                    if (flow.partner == null) TextButton(onClick = { step++ }) { Text(stringResource(R.string.setup_skip)) }
                }
                2 -> Page(stringResource(R.string.setup_perms), stringResource(R.string.setup_perms_text)) {
                    val fine = remember(permTick) { SyncService.has(context, Manifest.permission.ACCESS_FINE_LOCATION) }
                    PermissionCard(stringResource(R.string.perm_precise), stringResource(R.string.perm_precise_text), fine) {
                        askMany.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        val always = remember(permTick) { SyncService.has(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                        PermissionCard(
                            stringResource(R.string.perm_always),
                            stringResource(R.string.perm_always_text),
                            always, enabled = fine,
                        ) { askOne.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                        if (!always) {
                            Text(
                                stringResource(R.string.perm_always_warn),
                                color = StatusWarn, style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        val notify = remember(permTick) { SyncService.has(context, Manifest.permission.POST_NOTIFICATIONS) }
                        PermissionCard(stringResource(R.string.perm_notes), stringResource(R.string.perm_notes_text), notify) {
                            askOne.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                    val sms = remember(permTick) {
                        SyncService.has(context, Manifest.permission.SEND_SMS) && SyncService.has(context, Manifest.permission.RECEIVE_SMS)
                    }
                    PermissionCard(
                        stringResource(R.string.perm_sms),
                        stringResource(R.string.perm_sms_text),
                        sms,
                    ) { askMany.launch(arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)) }
                    if (!sms && Build.VERSION.SDK_INT >= 33) {
                        Text(
                            stringResource(R.string.perm_sms_restricted),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    }) { Text(stringResource(R.string.health_open_app_settings)) }
                }
                3 -> Page(stringResource(R.string.setup_running), stringResource(R.string.setup_running_text)) {
                    val unrestricted = remember(permTick) {
                        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
                    }
                    PermissionCard(stringResource(R.string.perm_battery), stringResource(R.string.perm_battery_text), unrestricted) {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                        }.onFailure { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        val kept = remember(permTick) { context.packageManager.isAutoRevokeWhitelisted }
                        PermissionCard(
                            stringResource(R.string.perm_keep),
                            stringResource(R.string.perm_keep_text),
                            kept,
                        ) {
                            context.startActivity(Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS, Uri.parse("package:${context.packageName}")))
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 31) {
                        val exact = remember(permTick) { context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() }
                        PermissionCard(
                            stringResource(R.string.perm_alarms),
                            stringResource(R.string.perm_alarms_text),
                            exact,
                        ) {
                            context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
                        }
                    }
                    Reason(
                        stringResource(R.string.setup_samsung),
                        stringResource(R.string.setup_samsung_text),
                    )
                }
                4 -> Page(stringResource(R.string.night_watch), stringResource(R.string.setup_night_text)) {
                    // Saved as they change (they used to be lost); untouched, the defaults 23 to 6 apply.
                    HourStepper(stringResource(R.string.night_from), nightStart) {
                        nightStart = it
                        prefs.edit { putInt("nightStart", it) }
                    }
                    HourStepper(stringResource(R.string.night_until), nightEnd) {
                        nightEnd = it
                        prefs.edit { putInt("nightEnd", it) }
                    }
                    Reason(stringResource(R.string.setup_not_sure), stringResource(R.string.setup_not_sure_text))
                }
                5 -> Page(stringResource(R.string.setup_pin), stringResource(R.string.setup_pin_text)) {
                    PinField(stringResource(R.string.setup_pin_field), pin) { pin = it }
                    PinField(stringResource(R.string.setup_pin_repeat), pin2) { pin2 = it }
                    if (pin2.length >= pin.length && pin2.isNotEmpty() && pin2 != pin) Text(stringResource(R.string.duress_no_match), color = MaterialTheme.colorScheme.error)
                    Panel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.duress_pin), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.optional_cap), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            stringResource(R.string.setup_duress_text),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (withDuress) {
                            PinField(stringResource(R.string.duress_pin), duress) { duress = it }
                            PinField(stringResource(R.string.duress_repeat), duress2) { duress2 = it }
                            if (duress2.length >= duress.length && duress2.isNotEmpty() && duress2 != duress) Text(stringResource(R.string.duress_no_match), color = MaterialTheme.colorScheme.error)
                            if (pin.isNotEmpty() && pin == duress) Text(stringResource(R.string.duress_same), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { withDuress = false; duress = ""; duress2 = "" }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.setup_later_it)) }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryButton(stringResource(R.string.setup_set_now), { withDuress = true })
                            }
                            Text(stringResource(R.string.setup_duress_later), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                // DEV ONLY: the practice step goes in the public clone (M19); official builds have no practice or test features.
                else -> Page(stringResource(R.string.setup_test), stringResource(R.string.setup_test_text, flow.partner ?: stringResource(R.string.them))) {
                    var sent by remember { mutableStateOf(false) }
                    OutlinedButton(
                        onClick = {
                            sent = true
                            scope.launch(Dispatchers.IO) { Sos.step(context) { p, o, n, c -> Sos.practice(p, o, n, c) } }
                        },
                        enabled = flow.confirmed && !sent,
                    ) { Text(stringResource(if (sent) R.string.setup_test_sent else R.string.setup_test_send)) }
                }
            }
        }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            if (step == 4) TextButton(onClick = {
                prefs.edit { putBoolean("nightWatch", false) }
                step++
            }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.setup_later)) }
            else if (step > 0) TextButton(onClick = { step-- }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.back)) } else Box(Modifier)
            MainButton(
                stringResource(when (step) { STEPS - 1 -> R.string.finish; 4 -> R.string.turn_on; else -> R.string.next }),
                {
                    if (step == 4) prefs.edit { putBoolean("nightWatch", true) }
                    // The PINs are never saved with the screen: turned or restarted since, they're typed again (an empty one would crash Pins.create).
                    if (step == STEPS - 1 && !pinsDone) step = 5
                    else if (step == STEPS - 1) {
                        saving = true
                        onDone(name.trim(), pin, if (withDuress) duress else "")
                    } else step++
                },
                Modifier.width(148.dp), enabled = canNext && !saving,
            )
        }
    }
}

@Composable
private fun Page(title: String, body: String, content: @Composable () -> Unit) {
    Text(title, style = MaterialTheme.typography.headlineLarge)
    Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(4.dp))
    content()
}

@Composable
private fun Reason(title: String, text: String) {
    Panel {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PermissionCard(title: String, text: String, granted: Boolean, enabled: Boolean = true, onAllow: () -> Unit) {
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            AnimatedVisibility(granted, enter = fadeIn(tween(200)) + scaleIn(tween(250, easing = EaseOut), 0.9f), exit = fadeOut(tween(120))) {
                StatusPill(stringResource(R.string.allowed), Tone.OK)
            }
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!granted) SecondaryButton(stringResource(R.string.health_allow), onAllow, Modifier.padding(top = 4.dp), enabled = enabled)
    }
}

@Composable
internal fun HourStepper(label: String, hour: Int, onChange: (Int) -> Unit) {
    val earlier = stringResource(R.string.hour_earlier, label)
    val later = stringResource(R.string.hour_later, label)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { onChange((hour + 23) % 24) }, Modifier.size(48.dp).semantics { contentDescription = earlier }, contentPadding = PaddingValues(0.dp)) { Text("−") }
            Text(String.format(java.util.Locale.ROOT, "%02d:00", hour), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = { onChange((hour + 1) % 24) }, Modifier.size(48.dp).semantics { contentDescription = later }, contentPadding = PaddingValues(0.dp)) { Text("+") }
        }
    }
}

@Composable
private fun PinField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { onChange(it.filter(Char::isDigit).take(8)) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true,
        visualTransformation = PinMask,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
