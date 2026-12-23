package app.safecircle

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/** A sentence from strings.xml plus its arguments, so rule code can say things without a Context. Arguments may be Txt too. */
data class Txt(val id: Int, val args: List<Any> = emptyList(), val count: Int? = null) {
    fun get(c: Context): String {
        val a = args.map { if (it is Txt) it.get(c) else it }.toTypedArray()
        return if (count != null) c.resources.getQuantityString(id, count, *a) else c.getString(id, *a)
    }
}

fun txt(id: Int, vararg args: Any) = Txt(id, args.toList())

/** A plurals entry; [count] picks the form and is usually also the first argument. */
fun plural(id: Int, count: Int, vararg args: Any) = Txt(id, args.toList(), count)

@Composable
fun Txt.str(): String {
    LocalConfiguration.current // read so a language change redraws the text
    return get(LocalContext.current)
}
