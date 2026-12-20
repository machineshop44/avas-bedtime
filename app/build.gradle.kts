import com.android.build.api.artifact.SingleArtifact
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/*
 * Release signing key lives OUTSIDE the repo (never committed). Resolution order:
 *   1. env AVA_RELEASE_STORE_FILE / _STORE_PASSWORD / _KEY_ALIAS / _KEY_PASSWORD
 *   2. properties file at env AVA_SIGNING_PROPERTIES, else ~/.ava-release/signing.properties
 *      (keys: storeFile, storePassword, keyAlias, keyPassword)
 * Without it, `assembleRelease` fails loudly instead of silently using the debug key.
 * See SIGNING.md for the one-time key-rotation story (no uninstall needed).
 */
val signingProps = Properties().apply {
    val explicit = System.getenv("AVA_SIGNING_PROPERTIES")
    val file = File(explicit ?: "${System.getProperty("user.home")}/.ava-release/signing.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
fun signingValue(envName: String, propName: String): String? =
    (System.getenv(envName) ?: signingProps.getProperty(propName))?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("AVA_RELEASE_STORE_FILE", "storeFile")
val releaseStorePassword = signingValue("AVA_RELEASE_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("AVA_RELEASE_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("AVA_RELEASE_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning = releaseStoreFile != null && releaseStorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null && File(releaseStoreFile).isFile

android {
    namespace = "com.avas.bedtime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.avas.bedtime"
        minSdk = 28
        targetSdk = 35
        versionCode = 62
        versionName = "0.6.20"
    }

    // Never re-zip APKs in publish scripts — that compresses resources.arsc and
    // breaks Package Installer / Files / Nearby Share installs.
    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = false
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // minSdk 28 => v2+v3 are enough. publish-apk-to-drive.ps1 re-signs the
                // result with apksigner so the debug-key lineage is embedded (key rotation).
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            // R8/resource shrinking intentionally off: the source is public (no secrecy to
            // gain) and there is no on-device test lab for an overnight child's app, so
            // minification risk > benefit. Revisit with an instrumented smoke test.
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    testOptions {
        unitTests {
            // android.util.Log etc. return defaults in plain JVM unit tests.
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

gradle.taskGraph.whenReady {
    if (hasTask(":app:packageRelease") && !hasReleaseSigning) {
        throw GradleException(
            "Release signing key not configured. Create ~/.ava-release/signing.properties " +
                "(storeFile, storePassword, keyAlias, keyPassword) or set AVA_RELEASE_* env vars. " +
                "Refusing to sign a release with the debug key. See SIGNING.md."
        )
    }
}

/**
 * CI gate on the MERGED release manifest: the only exported components may be the
 * launcher activity and the boot receiver; no debug components; no backup.
 */
abstract class VerifyReleaseManifest : DefaultTask() {
    @get:InputFile
    abstract val mergedManifest: RegularFileProperty

    @TaskAction
    fun verify() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(mergedManifest.get().asFile)
        val allowed = setOf("com.avas.bedtime.MainActivity", "com.avas.bedtime.session.BedtimeBootReceiver")
        val problems = mutableListOf<String>()
        val app = doc.getElementsByTagName("application").item(0) as org.w3c.dom.Element
        if (app.getAttributeNS(androidNs, "allowBackup") != "false") {
            problems += "application allowBackup must be false"
        }
        if (app.getAttributeNS(androidNs, "debuggable") == "true") {
            problems += "release is debuggable"
        }
        for (tag in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
            val nodes = app.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as org.w3c.dom.Element
                val name = el.getAttributeNS(androidNs, "name")
                if (name.contains("StressReceiver") || name.contains(".debug.")) {
                    problems += "debug component shipped in release: $name"
                }
                val exportedAttr = el.getAttributeNS(androidNs, "exported")
                val exported = when {
                    exportedAttr.isNotEmpty() -> exportedAttr == "true"
                    else -> el.getElementsByTagName("intent-filter").length > 0
                }
                if (exported && name !in allowed) problems += "unexpected exported $tag: $name"
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Release manifest check failed:\n - " + problems.joinToString("\n - "))
        }
        logger.lifecycle("Release manifest OK: only launcher + boot receiver exported")
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val verify = tasks.register<VerifyReleaseManifest>("verifyReleaseManifest") {
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
        tasks.matching { it.name == "assembleRelease" || it.name == "packageRelease" }
            .configureEach { dependsOn(verify) }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.4")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    implementation("androidx.media3:media3-exoplayer:1.4.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
