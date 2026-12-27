import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val rustDir = rootProject.file("rust")
val rustOutDir = layout.buildDirectory.dir("generated/rustJniLibs").get().asFile
val userHome = System.getProperty("user.home")
val osName = System.getProperty("os.name").lowercase(Locale.ROOT)
val isWin = osName.contains("win")
val isMac = osName.contains("mac")

fun resolveProjectOrSystemDir(rawPath: String?): File? {
    val trimmed = rawPath?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val candidate = File(trimmed)
    return if (candidate.isAbsolute) candidate else rootProject.file(trimmed)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) {
        f.inputStream().use(::load)
    }
}

val cargoHomeDir = resolveProjectOrSystemDir(System.getenv("CARGO_HOME")) ?: File(userHome, ".cargo")
val cargoExe = File(cargoHomeDir, if (isWin) "bin/cargo.exe" else "bin/cargo")
val cargoCmd = if (cargoExe.isFile) cargoExe.absolutePath else "cargo"

fun resolveSdkDir(): File {
    val fromProps = resolveProjectOrSystemDir(localProps.getProperty("sdk.dir"))
    if (fromProps != null && fromProps.isDirectory) return fromProps
    val fromEnv = resolveProjectOrSystemDir(System.getenv("ANDROID_HOME"))
        ?: resolveProjectOrSystemDir(System.getenv("ANDROID_SDK_ROOT"))
    if (fromEnv != null && fromEnv.isDirectory) return fromEnv
    val defaultRel = when {
        isWin -> "AppData/Local/Android/Sdk"
        isMac -> "Library/Android/sdk"
        else -> "Android/Sdk"
    }
    return File(userHome, defaultRel)
}

fun resolveNdkBin(): File {
    val preferredVersion = "28.2.13676358"
    val sdkDir = resolveSdkDir()
    var ndkDir = resolveProjectOrSystemDir(System.getenv("ANDROID_NDK_HOME"))
        ?: resolveProjectOrSystemDir(System.getenv("ANDROID_NDK_ROOT"))
        ?: resolveProjectOrSystemDir(localProps.getProperty("ndk.dir"))
    if (ndkDir == null || !ndkDir.isDirectory) {
        val preferred = File(sdkDir, "ndk/$preferredVersion")
        if (preferred.isDirectory) {
            ndkDir = preferred
        } else {
            val ndkRoot = File(sdkDir, "ndk")
            val installed = ndkRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { it.name }
                .orEmpty()
            if (installed.isNotEmpty()) {
                ndkDir = installed.last()
            }
        }
    }
    if (ndkDir == null || !ndkDir.isDirectory) {
        throw GradleException(
            "Android NDK not found. Install NDK $preferredVersion or set ANDROID_NDK_HOME / ANDROID_HOME."
        )
    }
    val prebuiltRoot = File(ndkDir, "toolchains/llvm/prebuilt")
    val hostTag = when {
        isWin -> "windows-x86_64"
        isMac -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    val preferredBin = File(prebuiltRoot, "$hostTag/bin")
    if (preferredBin.isDirectory) return preferredBin
    val anyBin = prebuiltRoot.listFiles()
        ?.filter { it.isDirectory }
        ?.map { File(it, "bin") }
        ?.firstOrNull { it.isDirectory }
    if (anyBin != null) return anyBin
    throw GradleException("LLVM toolchain bin directory not found under $prebuiltRoot.")
}

data class RustTarget(
    val triple: String,
    val abi: String,
    val clang: String,
    val envKey: String
)

val clangExt = if (isWin) ".cmd" else ""
val rustTargets = listOf(
    RustTarget(
        triple = "aarch64-linux-android",
        abi = "arm64-v8a",
        clang = "aarch64-linux-android26-clang$clangExt",
        envKey = "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
    ),
    RustTarget(
        triple = "armv7-linux-androideabi",
        abi = "armeabi-v7a",
        clang = "armv7a-linux-androideabi26-clang$clangExt",
        envKey = "CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"
    ),
    RustTarget(
        triple = "x86_64-linux-android",
        abi = "x86_64",
        clang = "x86_64-linux-android26-clang$clangExt",
        envKey = "CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
    ),
    RustTarget(
        triple = "i686-linux-android",
        abi = "x86",
        clang = "i686-linux-android26-clang$clangExt",
        envKey = "CARGO_TARGET_I686_LINUX_ANDROID_LINKER"
    )
)

tasks.register("buildRustLibs") {
    inputs.dir(File(rustDir, "wingbeat-core/src"))
    inputs.dir(File(rustDir, "wingbeat-jni/src"))
    inputs.file(File(rustDir, "Cargo.toml"))
    inputs.file(File(rustDir, "wingbeat-core/Cargo.toml"))
    inputs.file(File(rustDir, "wingbeat-jni/Cargo.toml"))
    inputs.file(File(rustDir, "Cargo.lock"))
    outputs.dir(rustOutDir)

    doLast {
        val ndkBin = resolveNdkBin()
        val arFile = File(ndkBin, if (isWin) "llvm-ar.exe" else "llvm-ar")
        if (!arFile.isFile) {
            throw GradleException("Missing llvm-ar at $arFile. Check your Android NDK installation.")
        }

        for (t in rustTargets) {
            val linkerFile = File(ndkBin, t.clang)
            if (!linkerFile.isFile) {
                throw GradleException("Missing Android clang linker at $linkerFile. Check your Android NDK installation.")
            }
            val normTriple = t.triple.uppercase(Locale.ROOT).replace('-', '_')
            val rustFlagsKey = "CARGO_TARGET_${normTriple}_RUSTFLAGS"
            val arKey = "CARGO_TARGET_${normTriple}_AR"

            val pb = ProcessBuilder(
                cargoCmd, "build", "--release",
                "--package", "wingbeat-jni",
                "--target", t.triple,
                "--lib"
            )
                .directory(rustDir)
                .inheritIO()
            val env = pb.environment()
            env[t.envKey] = linkerFile.absolutePath
            env[arKey] = arFile.absolutePath
            env[rustFlagsKey] = "-C link-arg=-Wl,-z,max-page-size=16384"
            val exitCode = pb.start().waitFor()
            if (exitCode != 0) {
                throw GradleException("cargo build failed for target ${t.triple} (exit code $exitCode).")
            }

            val srcSo = File(rustDir, "target/${t.triple}/release/libwingbeat.so")
            val dstDir = File(rustOutDir, t.abi)
            dstDir.mkdirs()
            srcSo.copyTo(File(dstDir, "libwingbeat.so"), overwrite = true)
        }
    }
}

val releaseKeystoreFile = resolveProjectOrSystemDir(System.getenv("WINGBEAT_KEYSTORE_PATH"))
val releaseKeystorePassword = System.getenv("WINGBEAT_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("WINGBEAT_KEY_ALIAS")
val releaseKeyPassword = System.getenv("WINGBEAT_KEY_PASSWORD")
val hasReleaseSigning = releaseKeystoreFile != null &&
    releaseKeystoreFile.isFile &&
    !releaseKeystorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

val appVersionName = rootProject.file("VERSION").readText().trim().also {
    if (!Regex("""^\d+\.\d+\.\d+$""").matches(it)) {
        throw GradleException("VERSION must follow MAJOR.MINOR.PATCH (found '$it').")
    }
}
val appVersionCode = appVersionName.split('.').let { (maj, min, pat) ->
    maj.toInt() * 10000 + min.toInt() * 100 + pat.toInt()
}

android {
    namespace = "com.shareaudio.offline"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shareaudio.offline"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }
    }

    sourceSets {
        named("main") {
            jniLibs.srcDir(rustOutDir)
        }
        named("test") {
            java.setSrcDirs(emptyList<File>())
            kotlin.setSrcDirs(listOf(rootProject.file("tests")))
        }
    }

    buildFeatures {
        buildConfig = false
        resValues = false
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        named("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        resources {
            excludes += listOf("/META-INF/**")
        }
        jniLibs {
            keepDebugSymbols += "**/libwingbeat.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        disable += setOf(
            "SetTextI18n",
            "OldTargetApi",
            "GradleDependency",
            "NewerVersionAvailable",
            "AndroidGradlePluginVersion"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn("buildRustLibs")
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    doFirst {
        if (!hasReleaseSigning) {
            throw GradleException(
                "Release builds require a signing keystore. Configure WINGBEAT_KEYSTORE_PATH, " +
                    "WINGBEAT_KEYSTORE_PASSWORD, WINGBEAT_KEY_ALIAS, and WINGBEAT_KEY_PASSWORD."
            )
        }
    }
}

tasks.matching {
    it.name in setOf("validateSigningRelease", "packageRelease", "assembleRelease", "bundleRelease")
}.configureEach {
    dependsOn(verifyReleaseSigning)
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
