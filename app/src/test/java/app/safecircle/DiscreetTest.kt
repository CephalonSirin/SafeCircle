package app.safecircle

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Discreet mode lives in the manifest: exactly one launcher entry may start enabled, and the other must be off. */
class DiscreetTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    private fun alias(name: String) = manifest.substringAfter("android:name=\".$name\"").substringBefore("</activity-alias>")

    @Test fun plainLauncherIsOnAndJotterIsOffByDefault() {
        assertTrue(alias("LauncherDefault").contains("android:enabled=\"true\""))
        assertTrue(alias("LauncherJotter").contains("android:enabled=\"false\""))
    }

    @Test fun bothEntriesLaunchTheSameActivityAndOnlyTheyAreLaunchers() {
        listOf("LauncherDefault", "LauncherJotter").forEach {
            val a = alias(it)
            assertTrue(it, a.contains("android:targetActivity=\".MainActivity\"") && a.contains("android.intent.category.LAUNCHER"))
        }
        assertTrue("MainActivity itself must not be a launcher", !manifest.substringAfter("android:name=\".MainActivity\"").substringBefore("<activity-alias").contains("LAUNCHER"))
    }

    @Test fun discreetIsOffByDefault() = assertTrue(!Discreet.on(FakePrefs()))
}
