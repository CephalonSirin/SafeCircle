package app.safecircle

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Reads the app's strings.xml files on the JVM, so tests can read a Txt in English (or any language) without Android. */
object Strings {
    class Lang(val strings: Map<String, String>, val plurals: Map<String, Map<String, String>>)

    private val cache = HashMap<String, Lang>()

    fun lang(folder: String): Lang = cache.getOrPut(folder) {
        val f = File("src/main/res/$folder/strings.xml")
        if (!f.exists()) return@getOrPut Lang(emptyMap(), emptyMap())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val s = LinkedHashMap<String, String>()
        val p = LinkedHashMap<String, Map<String, String>>()
        val strs = doc.getElementsByTagName("string")
        for (i in 0 until strs.length) (strs.item(i) as Element).let { s[it.getAttribute("name")] = unescape(it.textContent) }
        val pls = doc.getElementsByTagName("plurals")
        for (i in 0 until pls.length) {
            val e = pls.item(i) as Element
            val items = e.getElementsByTagName("item")
            p[e.getAttribute("name")] = (0 until items.length).associate { (items.item(it) as Element).let { x -> x.getAttribute("quantity") to unescape(x.textContent) } }
        }
        Lang(s, p)
    }

    private fun unescape(raw: String): String {
        val t = raw.trim().let { if (it.length >= 2 && it.startsWith('"') && it.endsWith('"')) it.substring(1, it.length - 1) else it }
        val b = StringBuilder()
        var i = 0
        while (i < t.length) {
            val ch = t[i]
            if (ch == '\\' && i + 1 < t.length) {
                b.append(when (val n = t[i + 1]) { 'n' -> '\n'; 't' -> '\t'; else -> n })
                i += 2
            } else { b.append(ch); i++ }
        }
        return b.toString()
    }

    private fun ids(kind: String) = runCatching { Class.forName("app.safecircle.R\$$kind").fields.associate { it.getInt(null) to it.name } }.getOrDefault(emptyMap())
    private val names by lazy { ids("string") }
    private val pluralNames by lazy { ids("plurals") }

    fun read(t: Txt, folder: String = "values"): String {
        val a = t.args.map { if (it is Txt) read(it, folder) else it }.toTypedArray()
        val l = lang(folder)
        val pattern = if (t.count != null) {
            val forms = l.plurals.getValue(pluralNames.getValue(t.id))
            forms[if (t.count == 1) "one" else "other"] ?: forms.getValue("other")
        } else l.strings.getValue(names.getValue(t.id))
        return if (a.isEmpty()) pattern else String.format(java.util.Locale.ROOT, pattern, *a)
    }
}

/** The English text of a Txt, as the phone would show it. */
val Txt.en: String get() = Strings.read(this)
