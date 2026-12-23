package app.safecircle

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/*
 * The small illustration set (M21): flat pictures drawn with ChatGPT for this app, one copy per
 * accent and light/dark (res/drawable-nodpi/art_<scene>_<accent>_<mode>.webp, cut from 1536 x 1024 sheets). Their
 * ground matches the Quiet page; in other themes they sit as a soft rounded tile. Decoration: screen readers skip them.
 */
enum class Scene { PEOPLE, NIGHT, JOURNEY, IDLE }

private val ART = mapOf(
    "people_lotus_light" to R.drawable.art_people_lotus_light, "people_lotus_dark" to R.drawable.art_people_lotus_dark,
    "people_indigo_light" to R.drawable.art_people_indigo_light, "people_indigo_dark" to R.drawable.art_people_indigo_dark,
    "night_lotus_light" to R.drawable.art_night_lotus_light, "night_lotus_dark" to R.drawable.art_night_lotus_dark,
    "night_indigo_light" to R.drawable.art_night_indigo_light, "night_indigo_dark" to R.drawable.art_night_indigo_dark,
    "journey_lotus_light" to R.drawable.art_journey_lotus_light, "journey_lotus_dark" to R.drawable.art_journey_lotus_dark,
    "journey_indigo_light" to R.drawable.art_journey_indigo_light, "journey_indigo_dark" to R.drawable.art_journey_indigo_dark,
    "idle_lotus_light" to R.drawable.art_idle_lotus_light, "idle_lotus_dark" to R.drawable.art_idle_lotus_dark,
    "idle_indigo_light" to R.drawable.art_idle_indigo_light, "idle_indigo_dark" to R.drawable.art_idle_indigo_dark,
)

/** One picture in the current accent and light/dark, cropped to fill its box (the pictures have room around them), in a rounded tile. */
@Composable
fun Art(scene: Scene, modifier: Modifier = Modifier) {
    val tones = LocalAccent.current
    val key = ACCENTS.first { it.light === tones || it.dark === tones }.key
    val accent = if (key == "mono") "indigo" else key // black and white: the indigo pictures with the colour taken out
    val id = ART.getValue("${scene.name.lowercase()}_${accent}_${if (LocalDark.current) "dark" else "light"}")
    val grey = if (key == "mono") androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix().apply { setToSaturation(0f) }) else null
    Image(painterResource(id), null, modifier.clip(MaterialTheme.shapes.extraLarge), contentScale = ContentScale.Crop, colorFilter = grey)
}

/** "Off" and other plain states: the same shape as [StatusPill], in a neutral grey (it isn't a status). */
@Composable
fun QuietPill(text: String) = Text(
    text, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
)

/** Battery next to someone's name (M21): a small chip, amber under 20%. */
@Composable
fun BatteryChip(level: Int) {
    val s = LocalStatus.current
    val low = level < 20
    val fg = if (low) s.warn else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.background(if (low) s.warnBg else MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BatteryIcon(level, fg)
        Text("$level%", style = MaterialTheme.typography.labelMedium, color = fg) // lang-ok: a number
    }
}

/** A picture used as a page's header: on the page itself, at a calm height. */
@Composable
fun ArtHeader(scene: Scene) = Art(scene, Modifier.fillMaxWidth().aspectRatio(2f))
