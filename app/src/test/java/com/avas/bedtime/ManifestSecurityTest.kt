package com.avas.bedtime

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Source-level guard that mirrors the build's verifyReleaseManifest task:
 * the main manifest exports only the launcher and the boot receiver, and the
 * adb stress receiver exists only in src/debug.
 */
class ManifestSecurityTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val toolsNs = "http://schemas.android.com/tools"

    private fun appDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return File(dir, "app")
            dir = dir.parentFile
        }
        error("app module not found")
    }

    private fun parse(file: File) = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun components(root: Element): List<Element> =
        listOf("activity", "activity-alias", "service", "receiver", "provider").flatMap { tag ->
            val nodes = root.getElementsByTagName(tag)
            (0 until nodes.length).map { nodes.item(it) as Element }
        }

    private fun isExported(el: Element): Boolean {
        val attr = el.getAttributeNS(androidNs, "exported")
        return if (attr.isNotEmpty()) attr == "true" else el.getElementsByTagName("intent-filter").length > 0
    }

    @Test
    fun mainManifestExportsOnlyLauncherAndBootReceiver() {
        val doc = parse(File(appDir(), "src/main/AndroidManifest.xml"))
        val app = doc.getElementsByTagName("application").item(0) as Element
        val exported = components(app)
            .filter { it.getAttributeNS(toolsNs, "node") != "remove" }
            .filter(::isExported)
            .map { it.getAttributeNS(androidNs, "name") }
            .toSet()
        assertEquals(setOf(".MainActivity", ".session.BedtimeBootReceiver"), exported)
    }

    @Test
    fun backupIsOffAndExtractionRulesExcludeEverything() {
        val app = parse(File(appDir(), "src/main/AndroidManifest.xml"))
            .getElementsByTagName("application").item(0) as Element
        assertEquals("false", app.getAttributeNS(androidNs, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(androidNs, "dataExtractionRules"))
        val rules = parse(File(appDir(), "src/main/res/xml/data_extraction_rules.xml"))
        for (section in listOf("cloud-backup", "device-transfer")) {
            val el = rules.getElementsByTagName(section).item(0) as Element
            assertTrue("$section must exclude data", el.getElementsByTagName("exclude").length >= 5)
            assertEquals("$section must not include anything", 0, el.getElementsByTagName("include").length)
        }
    }

    @Test
    fun libraryExportedProfileInstallReceiverIsRemoved() {
        val app = parse(File(appDir(), "src/main/AndroidManifest.xml"))
            .getElementsByTagName("application").item(0) as Element
        val removed = components(app).any {
            it.getAttributeNS(androidNs, "name") == "androidx.profileinstaller.ProfileInstallReceiver" &&
                it.getAttributeNS(toolsNs, "node") == "remove"
        }
        assertTrue(removed)
    }

    @Test
    fun stressReceiverExistsOnlyInDebugSourceSet() {
        val app = appDir()
        val main = File(app, "src/main/AndroidManifest.xml").readText()
        assertFalse("StressReceiver must not be in the main manifest", main.contains("StressReceiver"))
        assertFalse(File(app, "src/main/java/com/avas/bedtime/debug").exists())
        val strays = File(app, "src/main").walkTopDown().filter { it.isFile && it.name.contains("StressReceiver") }.toList()
        assertTrue("StressReceiver leaked into src/main: $strays", strays.isEmpty())
        assertTrue(File(app, "src/debug/java/com/avas/bedtime/debug/StressReceiver.kt").isFile)
        assertTrue(File(app, "src/debug/AndroidManifest.xml").readText().contains("StressReceiver"))
        // No other variant (release, staging, ...) may declare it.
        val others = File(app, "src").listFiles { f -> f.isDirectory && f.name !in setOf("main", "debug", "test") }
            .orEmpty()
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.readText().contains("StressReceiver") }.toList() }
        assertTrue("StressReceiver found outside debug: $others", others.isEmpty())
    }

    @Test
    fun releaseBuildTypeNeverFallsBackToTheDebugSigningConfig() {
        val gradle = File(appDir(), "build.gradle.kts").readText()
        val release = gradle.substringAfter("release {", "").substringBefore("proguardFiles")
        assertFalse(
            "release must not sign with the debug config",
            Regex("signingConfig\\s*=\\s*signingConfigs\\.getByName\\(\"debug\"\\)").containsMatchIn(release)
        )
    }

    @Test
    fun exactAlarmPermissionsAreSplitByAndroidVersion() {
        val root = parse(File(appDir(), "src/main/AndroidManifest.xml")).documentElement
        val nodes = root.getElementsByTagName("uses-permission")
        val perms = (0 until nodes.length).map { nodes.item(it) as Element }
            .associate {
                it.getAttributeNS(androidNs, "name") to it.getAttributeNS(androidNs, "maxSdkVersion")
            }
        assertEquals("32", perms["android.permission.SCHEDULE_EXACT_ALARM"])
        assertTrue(perms.containsKey("android.permission.USE_EXACT_ALARM"))
        assertEquals("", perms["android.permission.USE_EXACT_ALARM"])
        assertFalse(perms.isEmpty())
    }
}
