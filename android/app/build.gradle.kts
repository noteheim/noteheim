import com.android.build.api.artifact.SingleArtifact
import com.android.tools.profgen.ArtProfile
import com.android.tools.profgen.ArtProfileSerializer
import com.android.tools.profgen.MetadataVersion
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("androidx.baselineprofile")
}

// One version for all apps.
val version = Regex(""""version": "(\d+)\.(\d+)\.(\d+)"""").find(providers.fileContents(rootProject.layout.projectDirectory.file("../web/package.json")).asText.get())!!
val (major, minor, patch) = version.destructured

// -Pplay: the app for Google Play, where nothing may lead to a payment outside of it and only the store may update apps.
val play = providers.gradleProperty("play").isPresent

android {
    namespace = "com.noteheim.app"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "com.noteheim.app"
        minSdk = 29
        targetSdk = 36
        versionCode = major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
        versionName = "$major.$minor.$patch"
        // The hosted service and its website. Other addresses are only for development: -Pcloud=http://localhost:18787
        buildConfigField("String", "CLOUD", "\"${providers.gradleProperty("cloud").getOrElse("https://app.noteheim.com")}\"")
        buildConfigField("String", "SITE", "\"${providers.gradleProperty("site").getOrElse("https://noteheim.com")}\"")
        buildConfigField("boolean", "PLAY", "$play")
    }
    signingConfigs {
        // The release key comes from the environment (GitHub secrets). Without it, the build is signed for testing only.
        System.getenv("NOTEHEIM_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("NOTEHEIM_KEYSTORE_PASSWORD")
                keyAlias = "noteheim"
                keyPassword = System.getenv("NOTEHEIM_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    if (play) for (type in listOf("debug", "release")) sourceSets.getByName(type).manifest.srcFile("src/play/AndroidManifest.xml")
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Tables for ciphers that are not used here.
    packaging { resources.excludes += "org/bouncycastle/**" }
    dependenciesInfo { includeInApk = false }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.2")
    implementation("androidx.media3:media3-transformer:1.11.2")
    implementation("androidx.media3:media3-effect:1.11.2")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-gif:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    implementation("me.saket.telephoto:zoomable-image-coil3:0.19.0")
    implementation("io.nayuki:qrcodegen:1.8.0")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.33.0")
    implementation("org.unifiedpush.android:connector:3.3.6")
    implementation("org.unifiedpush.android:embedded-fcm-distributor:3.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0") // for the upgrade of the database
    baselineProfile(project(":baselineprofile"))
}

/** The same files as in the web app: what turns memos into text, and what stands in for a map. */
abstract class WebAssets : DefaultTask() {
    @get:InputFiles
    abstract val files: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun copy() = files.forEach { it.copyTo(assets.file(it.name).get().asFile, overwrite = true) }
}

androidComponents.onVariants { variant ->
    val web = rootProject.layout.projectDirectory.dir("../web")
    val task = tasks.register<WebAssets>("${variant.name}WebAssets") { files.from(web.file("public/speech.js"), web.file("src/lib/speech.json"), web.file("public/map.webp")) }
    variant.sources.assets!!.addGeneratedSourceDirectory(task, WebAssets::assets)
}

/**
 * Android 15 and newer compile an app while installing it when its profile is at assets/art-profile/baseline.prof.
 * The Android plugin only writes it for the Play Store and ProfileInstaller, which leaves a downloaded APK slow until
 * the phone optimizes apps overnight. This is the same profile in the format the installer reads.
 */
abstract class InstallProfile : DefaultTask() {
    @get:InputFiles
    abstract val compiled: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun convert() {
        fun read(name: String) = ArtProfile(compiled.asFileTree.single { it.name == name })!!
        val out = assets.file("art-profile/baseline.prof").get().asFile.apply { parentFile.mkdirs() }
        out.outputStream().use { read("baseline.prof").addMetadata(read("baseline.profm"), MetadataVersion.V_002).save(it, ArtProfileSerializer.V0_1_5_S) }
    }
}

if (!play) androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val task = tasks.register<InstallProfile>("installProfile") { compiled.from(tasks.named { it == "compileReleaseArtProfile" }) }
    variant.sources.assets!!.addGeneratedSourceDirectory(task, InstallProfile::assets)
}

/**
 * Compose brings a native library that AndroidX ships already stripped, so Gradle has no symbols to add to the bundle
 * and Google Play warns about missing native debug symbols. These companions were rebuilt from the matching AndroidX
 * source and match the shipped libraries byte for byte; the checksums tie each one to the library it describes.
 */
if (play) androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val libraryName = "libandroidx.graphics.path.so"
    val symbolFile = "$libraryName.dbg"
    val abis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    val companions = layout.projectDirectory.dir("src/play/graphics-path-symbols")
    val hashes = companions.file("checksums.properties")
    val mergedLibraries = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
    val output = layout.buildDirectory.dir("graphics-path-symbols")
    val prepareSymbols = tasks.register("prepareGraphicsPathDebugSymbols") {
        inputs.dir(mergedLibraries)
        inputs.file(hashes)
        for (abi in abis) inputs.file(companions.file("$abi/$symbolFile"))
        outputs.dir(output)
        doLast {
            val expected = Properties().apply { hashes.asFile.inputStream().use { load(it) } }
            val libraries = mergedLibraries.get().dir("lib").asFile
            val packagedAbis = libraries.listFiles().orEmpty()
                .filter { it.resolve(libraryName).isFile }
                .map { it.name }.toSet()
            check(packagedAbis == abis) {
                "Update graphics-path debug symbols for the packaged ABIs: $packagedAbis"
            }
            fun verify(file: File, key: String) {
                val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                check(HexFormat.of().formatHex(digest) == expected.getProperty(key)) {
                    "Update graphics-path debug symbols: checksum mismatch for $file"
                }
            }
            for (abi in abis) {
                verify(libraries.resolve("$abi/$libraryName"), "$abi.library")
                val source = companions.file("$abi/$symbolFile").asFile
                verify(source, "$abi.symbols")
                source.copyTo(output.get().file("$abi/$symbolFile").asFile, overwrite = true)
            }
        }
    }
    for (abi in abis) {
        val symbols = prepareSymbols.map { output.get().file("$abi/$symbolFile") }
        variant.bundleConfig.addMetadataFile("com.android.tools.build.debugsymbols/$abi", symbols)
    }
}
