import java.io.FileInputStream
import java.net.URI
import java.util.Properties
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.VariantOutputConfiguration.OutputType
import java.util.zip.ZipFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import com.android.build.api.variant.ResValue
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    kotlin("kapt")
}

android {
    namespace = "dev.minios.ocremote"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.minios.ocremote"
        minSdk = 26
        targetSdk = 36
        versionCode = 34
        versionName = "2.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            targetSdk = 36
            buildConfigField("boolean", "IS_PLAY", "false")
        }
        create("play") {
            dimension = "distribution"
            applicationIdSuffix = ".play"
            targetSdk = 36
            buildConfigField("boolean", "IS_PLAY", "true")
        }
    }

    splits.abi {
        isEnable = true
        reset()
        include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        isUniversalApk = true
    }

    val hasPropertiesFile = file("keystore/signing.properties").exists()
    if (hasPropertiesFile) {
        val props = Properties()
        props.load(FileInputStream(file("keystore/signing.properties")))
        val alias = props["keystore.alias"] as String
        signingConfigs {
            create("release") {
                storeFile = file(props["keystore"] as String)
                storePassword = props["keystore.password"] as String
                keyAlias = alias
                keyPassword = props["keystore.password"] as String
            }
        }
        productFlavors.getByName("full").signingConfig = signingConfigs.getByName("release")
    }

    fun playSigningValue(environment: String, property: String): String? =
        System.getenv(environment)?.takeIf { it.isNotBlank() }
            ?: providers.gradleProperty(property).orNull?.takeIf { it.isNotBlank() }

    val playSigning = if (providers.gradleProperty("playUnsigned").orNull == "true") List(4) { null } else listOf(
        playSigningValue("OC_PLAY_STORE_FILE", "playStoreFile"),
        playSigningValue("OC_PLAY_STORE_PASSWORD", "playStorePassword"),
        playSigningValue("OC_PLAY_KEY_ALIAS", "playKeyAlias"),
        playSigningValue("OC_PLAY_KEY_PASSWORD", "playKeyPassword"),
    )
    require(playSigning.all { it == null } || playSigning.all { it != null }) {
        "Play upload signing requires all four OC_PLAY_* variables or play signing Gradle properties"
    }
    if (playSigning.all { it != null }) {
        signingConfigs.create("playUpload") {
            storeFile = file(playSigning[0]!!)
            storePassword = playSigning[1]
            keyAlias = playSigning[2]
            keyPassword = playSigning[3]
        }
        productFlavors.getByName("play").signingConfig = signingConfigs.getByName("playUpload")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "OC Remote Dev"
        }
        release {
            manifestPlaceholders["appLabel"] = "@string/app_name"
            isMinifyEnabled = true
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
        resValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Firebase client configuration is optional. Only wire the matching Android package;
// Full, Play and debug have distinct application IDs.
val pushRelay = providers.gradleProperty("OC_PUSH_RELAY").orElse(providers.environmentVariable("OC_PUSH_RELAY"))
    .orNull.orEmpty().trimEnd('/')
val firebaseConfig = file(providers.gradleProperty("OC_FIREBASE_CONFIG").orElse("google-services.json").get())
    .takeIf { it.isFile && pushRelay.isNotEmpty() }?.let {
    require(URI(pushRelay).run {
        scheme == "https" && !host.isNullOrBlank() && userInfo == null && query == null && fragment == null && path.isEmpty()
    }) { "OC_PUSH_RELAY must be an HTTPS origin" }
    JsonSlurper().parse(it) as Map<*, *>
}
androidComponents.onVariants { variant ->
    val client = (firebaseConfig?.get("client") as? List<*>)?.filterIsInstance<Map<*, *>>()?.singleOrNull {
        val info = it["client_info"] as Map<*, *>
        (info["android_client_info"] as? Map<*, *>)?.get("package_name") == variant.applicationId.get()
    }
    fun pushString(name: String, value: Any?) {
        require(value is String && value.isNotBlank()) { "Missing Firebase option: $name" }
        variant.resValues.put(variant.makeResValueKey("string", name), ResValue(value, null))
    }
    if (client != null) {
        val project = firebaseConfig!!["project_info"] as Map<*, *>
        pushString("google_app_id", (client["client_info"] as Map<*, *>)["mobilesdk_app_id"])
        pushString("google_api_key", ((client["api_key"] as List<*>).first() as Map<*, *>)["current_key"])
        pushString("gcm_defaultSenderId", project["project_number"])
        pushString("project_id", project["project_id"])
    }
    pushString("oc_push_relay", if (client != null) pushRelay else "disabled")
    val fullRelease = variant.name == "fullRelease"
    // APK splits are configured module-wide; publish only the appropriate outputs per variant.
    // This does not change AAB packaging or the shared package/version/signing configuration.
    variant.outputs.forEach { output ->
        output.enabled.set(if (fullRelease) output.outputType == OutputType.ONE_OF_MANY
            else output.outputType != OutputType.ONE_OF_MANY)
    }
}

dependencies {
    // Android Core
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-process:2.8.4")
    implementation("com.google.firebase:firebase-messaging:24.1.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
    implementation("androidx.activity:activity-compose:1.9.1")

    // Compose
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("com.composables:icons-lucide:1.1.0")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("dev.chrisbanes.haze:haze:1.0.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Hilt DI
    implementation("com.google.dagger:hilt-android:2.51")
    kapt("com.google.dagger:hilt-android-compiler:2.51")

    // Ktor Client (OkHttp engine for proper SSE streaming support)
    val ktorVersion = "2.3.11"
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-okhttp:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-client-websockets:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-client-logging:$ktorVersion")
    implementation("io.ktor:ktor-client-auth:$ktorVersion")

    // Native audio tracks, ICE and DTLS/SRTP for server-brokered voice (Maven Central).
    implementation("io.github.webrtc-sdk:android:150.7871.04")

    // Kotlinx Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.1")
    implementation("com.google.code.gson:gson:2.11.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Markdown Rendering (mikepenz/multiplatform-markdown-renderer)
    val markdownRendererVersion = "0.28.0"
    implementation("com.mikepenz:multiplatform-markdown-renderer:$markdownRendererVersion")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:$markdownRendererVersion")
    implementation("com.mikepenz:multiplatform-markdown-renderer-coil2:$markdownRendererVersion")
    implementation("com.mikepenz:multiplatform-markdown-renderer-code:$markdownRendererVersion")

    // WebView fallback (kept for legacy)
    implementation("androidx.webkit:webkit:1.11.0")

    // Incremental Base64 decoding from V1 file JSON, without retaining the APK in memory.
    implementation("com.fasterxml.jackson.core:jackson-core:2.18.3")

    // DataStore for preferences
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Periodic settings synchronization
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Coil for image loading
    implementation("io.coil-kt:coil-compose:2.6.0")

    // Accompanist (for SwipeRefresh)
    implementation("com.google.accompanist:accompanist-swiperefresh:0.34.0")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}

kapt {
    correctErrorTypes = true
}

tasks.withType<Test>().configureEach {
    // Live fixtures change on every invocation; never reuse an earlier integration result.
    outputs.upToDateWhen { System.getenv("OC_LIVE_V2_URL") == null && System.getenv("OC_LIVE_V1_URL") == null }
}

// Check the actual merged manifest, including dependency contributions, for every variant.
androidComponents.onVariants { variant ->
    val taskSuffix = variant.name.replaceFirstChar { it.uppercase() }
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val isPlay = variant.productFlavors.any { it.first == "distribution" && it.second == "play" }
    val expectedId = "dev.minios.ocremote" + (if (isPlay) ".play" else "") +
        (if (variant.buildType == "debug") ".debug" else "")
    tasks.register("verify${taskSuffix}Distribution") {
        group = "verification"
        description = "Verify ${variant.name} merged identity, permissions and entrypoints"
        inputs.file(manifest)
        doLast {
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val document = factory.newDocumentBuilder().parse(manifest.get().asFile)
            val root = document.documentElement
            val ns = "http://schemas.android.com/apk/res/android"
            fun org.w3c.dom.Element.android(name: String) = getAttributeNS(ns, name)
            fun elements(tag: String) = document.getElementsByTagName(tag).let { nodes ->
                (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
            }
            check(root.getAttribute("package") == expectedId) { "Incorrect distribution application ID" }
            check(elements("uses-sdk").single().android("targetSdkVersion") == "36")
            check(elements("activity").any { it.android("name") == "dev.minios.ocremote.MainActivity" && it.android("exported") == "true" })
            check(elements("provider").any { it.android("authorities") == "$expectedId.fileprovider" && it.android("exported") == "false" })
            check(elements("service").any { it.android("name") == "dev.minios.ocremote.service.OpenCodeConnectionService" &&
                it.android("foregroundServiceType") == "dataSync" && it.android("exported") == "false" })
            val permissions = elements("uses-permission").map { it.android("name") }
            val restricted = listOf("android.permission.REQUEST_INSTALL_PACKAGES",
                "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "com.termux.permission.RUN_COMMAND")
            check(restricted.all { (it in permissions) == !isPlay }) { "Incorrect distribution permissions" }
            check(elements("package").any { it.android("name") == "com.termux" } == !isPlay)
            check(elements("receiver").any { it.android("name") == "dev.minios.ocremote.data.repository.TermuxCommandReceiver" } == !isPlay)
            val app = elements("application").single()
            check(app.android("usesCleartextTraffic") == (!isPlay).toString())
            if (isPlay) check(app.android("networkSecurityConfig") == "@xml/play_network_security_config")
            logger.lifecycle("Verified {}: {} (target 36)", variant.name, expectedId)
        }
    }
}

tasks.register("verifyPlayReleaseNativeAlignment") {
    group = "verification"
    description = "Check Play AAB 64-bit ELF loads and requested 16KB APK packaging (not runtime proof)"
    dependsOn("bundlePlayRelease")
    val bundle = layout.buildDirectory.file("outputs/bundle/playRelease/app-play-release.aab")
    inputs.file(bundle)
    doLast {
        ZipFile(bundle.get().asFile).use { zip ->
            val config = zip.getInputStream(zip.getEntry("BundleConfig.pb")).use {
                com.android.bundle.Config.BundleConfig.parseFrom(it)
            }
            check(config.optimizations.uncompressNativeLibraries.enabled) { "Expected uncompressed native APK packaging" }
            check(config.optimizations.uncompressNativeLibraries.alignment ==
                com.android.bundle.Config.UncompressNativeLibraries.PageAlignment.PAGE_ALIGNMENT_16K) {
                "Play AAB must request PAGE_ALIGNMENT_16K"
            }
            val libraries = zip.entries().asSequence().filter { it.name.startsWith("base/lib/") && it.name.endsWith(".so") }.toList()
            check(libraries.isNotEmpty()) { "Expected packaged native dependency inventory" }
            val abis = libraries.map { it.name.split('/')[2] }.toSet()
            if ("armeabi-v7a" in abis) check("arm64-v8a" in abis)
            if ("x86" in abis) check("x86_64" in abis)
            libraries.forEach { entry ->
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                check(bytes.take(4) == listOf<Byte>(0x7f, 0x45, 0x4c, 0x46)) { "Not ELF: ${entry.name}" }
                val is64 = bytes[4].toInt() == 2
                val buffer = ByteBuffer.wrap(bytes).order(if (bytes[5].toInt() == 1)
                    ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
                val phoff = if (is64) buffer.getLong(32).toInt() else buffer.getInt(28)
                val phsize = buffer.getShort(if (is64) 54 else 42).toInt() and 0xffff
                val phcount = buffer.getShort(if (is64) 56 else 44).toInt() and 0xffff
                data class Segment(val type: Int, val offset: Long, val address: Long, val size: Long, val alignment: Long)
                val segments = (0 until phcount).map { i ->
                    val at = phoff + i * phsize
                    if (is64) Segment(buffer.getInt(at), buffer.getLong(at + 8), buffer.getLong(at + 16),
                        buffer.getLong(at + 40), buffer.getLong(at + 48))
                    else Segment(buffer.getInt(at), buffer.getInt(at + 4).toLong() and 0xffffffffL,
                        buffer.getInt(at + 8).toLong() and 0xffffffffL, buffer.getInt(at + 20).toLong() and 0xffffffffL,
                        buffer.getInt(at + 28).toLong() and 0xffffffffL)
                }
                val loads = segments.filter { it.type == 1 }
                check(loads.isNotEmpty())
                if (is64) {
                    check(loads.all { it.alignment >= 16384 && (it.address - it.offset) % 16384 == 0L }) {
                        "64-bit ELF loads are not 16KB aligned: ${entry.name}"
                    }
                    segments.filter { it.type == 0x6474e552 }.forEach { relro ->
                        val end = relro.address + relro.size
                        check(end % 16384 == 0L || loads.none { load -> load.address <= relro.address && load.address + load.size > end }) {
                            "RELRO may share its final 16KB page with writable data: ${entry.name}"
                        }
                    }
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                logger.lifecycle("{}: {} bytes, ELF{}, LOAD align {}, SHA-256 {}", entry.name, bytes.size,
                    if (is64) 64 else 32, loads.map { it.alignment }.distinct(), digest)
            }
            logger.lifecycle("AAB requests PAGE_ALIGNMENT_16K; {} native libraries, ABIs {}. Device runtime remains unverified.", libraries.size, abis)
        }
    }
}
