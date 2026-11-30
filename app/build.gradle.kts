import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val soulseekTargets = mapOf(
    "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android"),
    "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi"),
    "x86" to ("i686-linux-android" to "i686-linux-android"),
    "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android"),
)
val supportedAbis = soulseekTargets.keys
val splitApks = providers.gradleProperty("evannaAbiSplits").map(String::toBoolean).getOrElse(false)
val sourcesQa = providers.gradleProperty("evannaSourcesQa").map(String::toBoolean).getOrElse(false)
val selectedAbis = if (splitApks) supportedAbis else setOf(if (sourcesQa) "x86_64" else "arm64-v8a")
val soulseekJni = layout.buildDirectory.dir("generated/soulseek/jni")

android {
    namespace = "com.evanna.player"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.evanna.player"
        minSdk = 28
        targetSdk = 36
        versionCode = 10
        versionName = "1.7.2"
        testInstrumentationRunner = "com.evanna.player.playback.UsbAdapterProbe"
        if (!splitApks) ndk { abiFilters += if (sourcesQa) "x86_64" else "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
    }

    splits {
        abi {
            isEnable = splitApks
            reset()
            include(*supportedAbis.toTypedArray())
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (sourcesQa) ".sourcesqa" else ".dev"
            manifestPlaceholders["evannaDebugLabel"] = if (sourcesQa) "Evanna Sources QA" else "Evanna Dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets.getByName("main").jniLibs.srcDirs(
        soulseekJni,
        rootProject.file("third_party/libtorrent4j/android"),
    )
    packaging.resources.excludes.add("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

val ndkDirectory = androidComponents.sdkComponents.ndkDirectory
val rustCrate = rootProject.file("native/soulseek")
val cargoTarget = rustCrate.resolve("target")
val hostOs = System.getProperty("os.name").lowercase()
val windows = hostOs.startsWith("windows")
val ndkHost = when {
    windows -> "windows-x86_64"
    hostOs.startsWith("mac") -> "darwin-x86_64"
    else -> "linux-x86_64"
}

val buildSoulseek = selectedAbis.map { abi ->
    val (target, clangPrefix) = soulseekTargets.getValue(abi)
    val library = soulseekJni.map { it.file("$abi/libevanna_soulseek.so") }
    tasks.register<Exec>("buildSoulseek-${abi}") {
        inputs.files(
            rootProject.fileTree("native/soulseek") { include("Cargo.toml", "Cargo.lock", "src/**") },
            rootProject.fileTree("third_party/soulseek-rs") { include("Cargo.toml", "src/**") },
        ).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.property("androidNdkVersion", android.ndkVersion)
        inputs.property("androidApi", android.defaultConfig.minSdk!!)
        outputs.file(library)
        workingDir(rustCrate)
        val windowsRust = "stable-x86_64-pc-windows-gnu"
        commandLine(listOf("cargo") + (if (windows) listOf("+$windowsRust") else emptyList()) +
            listOf("build", "--locked", "--release", "--target", target, "--target-dir", cargoTarget.absolutePath))
        val api = android.defaultConfig.minSdk
        doFirst {
            val suffix = if (windows) ".cmd" else ""
            val linker = ndkDirectory.get().asFile.resolve("toolchains/llvm/prebuilt/$ndkHost/bin/$clangPrefix${api}-clang$suffix")
            check(linker.isFile) { "Missing Android NDK linker $linker" }
            environment("CARGO_TARGET_${target.uppercase().replace('-', '_')}_LINKER", linker.absolutePath)
            environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
            if (windows) {
                val rustupHome = System.getenv("RUSTUP_HOME") ?: "${System.getProperty("user.home")}/.rustup"
                val mingw = File(rustupHome, "toolchains/$windowsRust/lib/rustlib/x86_64-pc-windows-gnu/bin/self-contained")
                environment("PATH", "${mingw.absolutePath};${System.getenv("PATH")}")
            }
        }
        doLast {
            val destination = library.get().asFile.toPath()
            Files.createDirectories(destination.parent)
            Files.copy(cargoTarget.resolve("$target/release/libevanna_soulseek.so").toPath(), destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(buildSoulseek) }

dependencies {
    coreLibraryDesugaring(libs.desugar.nio)
    implementation(libs.jsoup)
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    implementation(project(":usbaudio"))
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.icons)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)
    implementation(libs.smbj)
    testImplementation(libs.junit)
}
