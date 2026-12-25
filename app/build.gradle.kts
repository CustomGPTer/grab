import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.util.Properties
import java.util.zip.ZipFile as JdkZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing: put grab-release.jks in the project folder next to keystore.properties.
// Without them the release build is simply left unsigned.
val keystore = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val keystoreFile = keystore.getProperty("storeFile")?.let { rootProject.file(it) }?.takeIf { it.exists() }

android {
    namespace = "uk.jj.grab"
    compileSdk = 35

    defaultConfig {
        applicationId = "uk.jj.grab"
        minSdk = 29
        targetSdk = 35
        versionCode = 13
        versionName = "2.2.5"
        // Galaxy S23 is arm64. Add "armeabi-v7a" if you ever need 32-bit devices.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        if (keystoreFile != null) create("release") {
            storeFile = keystoreFile
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Required by youtubedl-android: native libs must be extracted, not loaded from inside the APK.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // The patched copy made below comes first and is the one that is used.
            pickFirsts += "lib/arm64-v8a/libffmpeg.zip.so"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

val youtubedlAndroid = "0.18.1"

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.12.1")
    // Built-in player for downloaded files
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // yt-dlp + ffmpeg bundled for Android (GPL-3.0)
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // real JSON parser for unit tests (Android's is a stub off-device)
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation(platform("androidx.compose:compose-bom:2024.10.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

/*
 * Phones with 16 KB memory pages can only load libraries laid out for them. All of ffmpeg's are except five
 * WebP ones, which it cannot start without. This puts the rebuilt ones in engine/webp-16k (see the README
 * there) into ffmpeg's archive. Everything else in it is copied across untouched.
 */
val ffmpegAar: Configuration by configurations.creating { isTransitive = false }
dependencies { ffmpegAar("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid@aar") }

abstract class PatchFfmpeg : DefaultTask() {
    @get:InputFiles abstract val aar: ConfigurableFileCollection
    @get:InputDirectory abstract val replacements: DirectoryProperty
    @get:OutputDirectory abstract val out: DirectoryProperty

    @TaskAction fun run() {
        val abi = "arm64-v8a"
        val dest = out.get().asFile.resolve(abi).apply { deleteRecursively(); mkdirs() }
        val inner = temporaryDir.resolve("libffmpeg.zip")
        JdkZipFile(aar.singleFile).use { z ->
            z.getInputStream(z.getEntry("jni/$abi/libffmpeg.zip.so")).use { i -> inner.outputStream().use { i.copyTo(it) } }
        }
        val fresh = replacements.get().asFile.resolve(abi).listFiles()!!.filter { it.extension == "so" }.associateBy { "usr/lib/${it.name}" }
        var swapped = 0
        ZipFile(inner).use { from ->
            ZipArchiveOutputStream(dest.resolve("libffmpeg.zip.so")).use { to ->
                for (e in from.entriesInPhysicalOrder) {
                    val new = fresh[e.name]
                    // Copied raw, so links and file modes stay as they are.
                    if (new == null) to.addRawArchiveEntry(e, from.getRawInputStream(e))
                    else {
                        val n = org.apache.commons.compress.archivers.zip.ZipArchiveEntry(e.name)
                        n.time = e.time
                        n.unixMode = e.unixMode
                        to.putArchiveEntry(n); new.inputStream().use { it.copyTo(to) }; to.closeArchiveEntry()
                        swapped++
                    }
                }
            }
        }
        check(swapped == fresh.size) { "Only $swapped of ${fresh.size} WebP libraries were found in ffmpeg's archive. Has it been updated?" }
    }
}

val patchFfmpeg = tasks.register<PatchFfmpeg>("patchFfmpeg") {
    aar.from(ffmpegAar)
    replacements.set(rootProject.layout.projectDirectory.dir("engine/webp-16k"))
    out.set(layout.buildDirectory.dir("generated/ffmpeg16k"))
}
androidComponents.onVariants { v -> v.sources.jniLibs?.addGeneratedSourceDirectory(patchFfmpeg, PatchFfmpeg::out) }
