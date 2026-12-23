package app.safecircle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M20: every sentence the user sees comes from strings.xml, and every language has every key with the same placeholders. */
class LanguageTest {
    private val languages = listOf("values-hi")
    private val placeholder = Regex("%(\\d+\\$)?[sdf]")

    private fun holders(s: String) = placeholder.findAll(s).map { it.value }.toSortedSet()

    @Test
    fun everyLanguageHasEveryKey() {
        val en = Strings.lang("values")
        assertTrue("strings.xml is empty", en.strings.isNotEmpty())
        for (folder in languages) {
            val l = Strings.lang(folder)
            assertEquals("$folder: missing strings", emptySet<String>(), en.strings.keys - l.strings.keys)
            assertEquals("$folder: strings English doesn't have", emptySet<String>(), l.strings.keys - en.strings.keys)
            assertEquals("$folder: missing plurals", emptySet<String>(), en.plurals.keys - l.plurals.keys)
            assertEquals("$folder: plurals English doesn't have", emptySet<String>(), l.plurals.keys - en.plurals.keys)
            for ((k, v) in en.strings) assertEquals("$folder/$k placeholders", holders(v), holders(l.strings.getValue(k)))
            for ((k, forms) in en.plurals) {
                val other = l.plurals.getValue(k)["other"]
                assertTrue("$folder/$k has no 'other' form", other != null)
                assertEquals("$folder/$k placeholders", holders(forms.getValue("other")), holders(other!!))
            }
        }
    }

    @Test
    fun localeConfigListsEveryLanguage() {
        val config = File("src/main/res/xml/locales_config.xml").readText()
        for (folder in languages) assertTrue(folder, config.contains("\"${folder.removePrefix("values-")}\""))
        assertTrue(config.contains("\"en\""))
    }

    /** One string literal in the Kotlin source, with template parts (`$x`, `${...}`) left out. */
    class Lit(val file: String, val line: Int, val text: String, val before: String)

    /** A small Kotlin lexer: skips comments and char literals, walks into `${...}` so nested strings are found too. */
    private fun literals(file: File): List<Lit> {
        val s = file.readText()
        val out = ArrayList<Lit>()
        var i = 0
        fun lineAt(p: Int) = s.substring(0, p).count { it == '\n' } + 1
        fun lineStart(p: Int) = s.lastIndexOf('\n', p - 1) + 1
        fun code(stopAtBrace: Boolean) {
            var depth = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    s.startsWith("//", i) -> i = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                    s.startsWith("/*", i) -> i = s.indexOf("*/", i + 2) + 2
                    c == '\'' -> { i++; if (s[i] == '\\') i++; i = s.indexOf('\'', i + 1) + 1 }
                    c == '"' -> {
                        val raw = s.startsWith("\"\"\"", i)
                        val start = i
                        i += if (raw) 3 else 1
                        val b = StringBuilder()
                        while (i < s.length) {
                            if (raw && s.startsWith("\"\"\"", i)) { i += 3; break }
                            if (!raw && s[i] == '"') { i++; break }
                            if (!raw && s[i] == '\\') { b.append(s[i + 1]); i += 2; continue }
                            if (s.startsWith("\${", i)) { i += 2; code(true); b.append(' '); continue }
                            if (s[i] == '$' && i + 1 < s.length && s[i + 1].isLetter()) { i++; while (i < s.length && s[i].isLetterOrDigit()) i++; b.append(' '); continue }
                            b.append(s[i]); i++
                        }
                        out += Lit(file.name, lineAt(start), b.toString(), s.substring(lineStart(start), start))
                    }
                    c == '{' -> { depth++; i++ }
                    c == '}' -> { if (stopAtBrace && depth == 0) { i++; return }; depth--; i++ }
                    else -> i++
                }
            }
        }
        code(false)
        return out
    }

    private val sentence = Regex("[A-Za-z]{2,}[,.!?']?\\s+[A-Za-z]{2,}")
    private val uiSlot = Regex("(\\b[A-Z]\\w*\\(|=|->|\\belse|\\?:|\\bto|\\btakeIf \\{|\\btakeUnless \\{|\\bIcon\\([^()]*,)$")
    private val word = Regex("\\b[A-Z][a-z]{2,}\\b")

    /** Lines that legitimately hold English: logs, database queries, errors no user sees. */
    private fun exempt(line: String) = "lang-ok" in line || "Log." in line || "@Query" in line || "error(" in line || "require(" in line || "check(" in line

    @Test
    fun noHardcodedSentences() {
        val src = File("src/main/java/app/safecircle")
        // Dev*.kt (DevRelay.kt and the overhaul's test sections) is the dev-only Testing page, removed in the public clone; it stays English.
        val files = src.listFiles()!!.filter { it.name.endsWith(".kt") && !it.name.startsWith("Dev") }.sortedBy { it.name }
        val found = files.flatMap { f ->
            val lines = f.readLines()
            literals(f).filter { l ->
                val bad = sentence.containsMatchIn(l.text) || (word.containsMatchIn(l.text) && uiSlot.containsMatchIn(l.before.trimEnd()))
                bad && !exempt(lines[l.line - 1])
            }.map { "${it.file}:${it.line} \"${it.text.take(60)}\"" }
        }
        assertTrue("${found.size} hardcoded UI sentences (move them to strings.xml, or mark a non-UI line // lang-ok):\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test
    fun formattingNeverDependsOnTheLanguage() {
        // A Marathi phone writes digits as Devanagari: anything formatted for the wire or a file must say Locale.ROOT.
        val src = File("src/main/java/app/safecircle")
        val bad = src.listFiles()!!.filter { it.name.endsWith(".kt") }.flatMap { f ->
            f.readLines().mapIndexedNotNull { n, line ->
                val t = line.substringBefore("//")
                if ((t.contains("String.format(") && !t.contains("String.format(Locale.ROOT") && !t.contains("String.format(java.util.Locale.ROOT")) || Regex("\"\\.format\\(").containsMatchIn(t))
                    "${f.name}:${n + 1}" else null
            }
        }
        assertTrue("format without Locale.ROOT:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
