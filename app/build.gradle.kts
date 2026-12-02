plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.googleKsp)
    alias(libs.plugins.compose.compiler)
}

// LAB ONLY: PairIP StartupLauncher.launch stub diagnostic (docs/lab/pairip/LAB_STARTUP_STUB.md).
// Off by default; opt in with -Pgpp.pairipLabStubStartupLauncher=true for a lab Manager build.
val pairIpLabStubStartupLauncher = providers.gradleProperty("gpp.pairipLabStubStartupLauncher")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: skip the SignatureCheck/LicenseClient DEX stubs to test whether the
// native VM crash is a DEX-integrity reaction. Off by default.
val pairIpLabSkipIntegrityStubs = providers.gradleProperty("gpp.pairipLabSkipIntegrityStubs")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: hold one dummy fd before PairIP's VMRunner opens the base-APK ZipFile,
// shifting the VM's /proc/self/fd/N by one (197500 selector test). Off by default.
val pairIpLabFdShift = providers.gradleProperty("gpp.pairipLabFdShift")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: runtime port of the four pairipfix Java hook groups (197500 E2E).
// Pair with -Pgpp.pairipLabSkipIntegrityStubs=true for a clean A/B (no DEX stubs).
val pairIpLabPairipfix = providers.gradleProperty("gpp.pairipLabPairipfix")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: install the pairipfix runtime hooks on the stock Play package too
// (stock 197500 + Vector on the A2 Lite: the Play license is absent, so the
// LicenseClient/LicenseActivity hooks must run on com.grindrapp.android).
// Off by default; the clone behavior is unchanged.
val pairIpLabPairipfixStock = providers.gradleProperty("gpp.pairipLabPairipfixStock")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: in-memory PairIP VM program patch (197500). Hooks VmDecryptor.decrypt
// AFTER / VMRunner.executeVM BEFORE and applies a versionCode-keyed byte patch to
// the VM program array. Never enabled by default; no release behavior change.
val pairIpLabVmPatch = providers.gradleProperty("gpp.pairipLabVmPatch")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: feed the stock Play APK to the VM's native APK check via fd 66.
val pairIpLabStockApkFd = providers.gradleProperty("gpp.pairipLabStockApkFd")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY (197500): load libpairipcore.so from the Play-signed stock split
// (donor lib) instead of the clone's own split, via a Runtime.loadLibrary0
// redirect + nativeLoad. Tests whether the VM keys on the lib's backing APK
// signing block. Off by default; no product behavior change.
val pairIpLabDonorLib = providers.gradleProperty("gpp.pairipLabDonorLib")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: dump PairIP static String bags from the stock app (Vector/Alloy) to
// <external files>/pairip-seeds-197500.json for the StartupLauncher-stub path.
val pairIpLabDumpSeeds = providers.gradleProperty("gpp.pairipLabDumpSeeds")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: seed the 197500 PairIP string bags from the stock dump when the startup
// VM is skipped (picarica StartupLauncher.launch return-void path).
val pairIpLabStringSeeds197500 = providers.gradleProperty("gpp.pairipLabStringSeeds197500")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: prepend super.onCreate() to the PairIP-virtualized HomeActivity /
// ProxyBillingActivity onCreate bridges (pre-PairIP 179451 reference).
val pairIpLabDeVirtualize = providers.gradleProperty("gpp.pairipLabDeVirtualize")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: seccomp /proc/self/maps sanitizer for the PairIP native VM. Hides
// injected mappings from the VM's maps/smaps/map_files view. Off by default.
val pairIpLabMapsSanitizer = providers.gradleProperty("gpp.pairipLabMapsSanitizer")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: discovery mode. Log every /proc open/readlinkat with its result
// instead of sanitizing. Off by default.
val pairIpLabMapsLog = providers.gradleProperty("gpp.pairipLabMapsLog")
    .map { it.toBoolean() }
    .getOrElse(false)

// LAB ONLY: load the Alloy/embed module into the host but install no hooks. Isolates
// "module code mapped in the process" from "module hooks" for the PairIP VM check.
val alloyLabMinimal = providers.gradleProperty("gpp.alloyLabMinimal")
    .map { it.toBoolean() }
    .getOrElse(false)

android {
    namespace = "dev.fatter.gpp"
    // libxposed service/interface 102.0.0 require compileSdk ≥ 37 (ADR 0008).
    compileSdk = 37

    defaultConfig {
        // Pack-driven / version-agnostic: no BuildConfig tip destiny for Grindr host versions.
        // Module versionName must NOT embed the Grindr host version (CI/artifacts stay gpp-scoped).
        val gitCommitHash = getGitCommitHash() ?: "unknown"

        // applicationId set per delivery flavor (ADR 0005)
        minSdk = 26
        targetSdk = 34
        versionCode = 17
        versionName = "5.0.0-dev-$gitCommitHash"
        // LAB ONLY: false for every product build unless the Gradle property is set.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_STUB_STARTUP_LAUNCHER",
            pairIpLabStubStartupLauncher.toString(),
        )
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_SKIP_INTEGRITY_STUBS",
            pairIpLabSkipIntegrityStubs.toString(),
        )
        // LAB ONLY: fd-shift shim for the 197500 PairIP VM selector test.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_FD_SHIFT",
            pairIpLabFdShift.toString(),
        )
        // LAB ONLY: pairipfix runtime Java hook groups (197500 E2E).
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_PAIRIPFIX",
            pairIpLabPairipfix.toString(),
        )
        // LAB ONLY: pairipfix hooks on the stock Play package (stock + Vector).
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_PAIRIPFIX_STOCK",
            pairIpLabPairipfixStock.toString(),
        )
        // LAB ONLY: in-memory PairIP VM program patch (versionCode-keyed pack).
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_VM_PATCH",
            pairIpLabVmPatch.toString(),
        )
        // LAB ONLY: feed the stock Play APK to the VM's native APK check via fd 66.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_STOCK_APK_FD",
            pairIpLabStockApkFd.toString(),
        )
        // LAB ONLY: donor lib — load libpairipcore.so from the Play-signed stock split.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_DONOR_LIB",
            pairIpLabDonorLib.toString(),
        )
        // LAB ONLY: dump PairIP static String bags from the stock app.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_DUMP_SEEDS",
            pairIpLabDumpSeeds.toString(),
        )
        // LAB ONLY: seed the 197500 PairIP string bags (StartupLauncher stub path).
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_STRING_SEEDS_197500",
            pairIpLabStringSeeds197500.toString(),
        )
        // LAB ONLY: prepend super.onCreate() to the VM onCreate bridges.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_DE_VIRTUALIZE",
            pairIpLabDeVirtualize.toString(),
        )
        // LAB ONLY: seccomp maps/smaps sanitizer for the PairIP native VM.
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_MAPS_SANITIZER",
            pairIpLabMapsSanitizer.toString(),
        )
        // LAB ONLY: log /proc open/readlinkat results (discovery mode).
        buildConfigField(
            "boolean",
            "PAIRIP_LAB_MAPS_LOG",
            pairIpLabMapsLog.toString(),
        )
        // LAB ONLY: module loaded but no hooks installed.
        buildConfigField(
            "boolean",
            "ALLOY_LAB_MINIMAL",
            alloyLabMinimal.toString(),
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "delivery"
    productFlavors {
        create("morphe") {
            dimension = "delivery"
            applicationId = "dev.fatter.gpp.morphe"
            buildConfigField("String", "DELIVERY_CHANNEL", "\"morphe\"")
        }
        create("alloy") {
            dimension = "delivery"
            applicationId = "dev.fatter.gpp.alloy"
            buildConfigField("String", "DELIVERY_CHANNEL", "\"alloy\"")
        }
        // Internal slim -m payload (not a primary Releases product). ADR 0005.
        create("embed") {
            dimension = "delivery"
            applicationId = "dev.fatter.gpp.morphe.payload"
            buildConfigField("String", "DELIVERY_CHANNEL", "\"embed\"")
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
        compose = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    sourceSets {
        // Manager UI — morphe + alloy only (not slim embed).
        // Register on both java + kotlin dirs so AGP built-in Kotlin picks .kt files.
        getByName("morphe") {
            java.directories.add("src/manager/java")
            kotlin.directories.add("src/manager/java")
            // Rootless Install / Play / LSPatch orchestration
            java.directories.add("src/manager-install/java")
            kotlin.directories.add("src/manager-install/java")
            // Morphe B DEX rewriter (ADR 0007)
            java.directories.add("src/morphe-b/java")
            kotlin.directories.add("src/morphe-b/java")
            // Play download is pack-aware: it reads assets/mappings/index.json.
            assets.directories.add("src/module/assets")
        }
        getByName("alloy") {
            java.directories.add("src/manager/java")
            kotlin.directories.add("src/manager/java")
            // Vector module runtime + mapping packs
            java.directories.add("src/module/java")
            kotlin.directories.add("src/module/java")
            // Alloy-only Manager↔Vector service bridge
            java.directories.add("src/alloy/java")
            kotlin.directories.add("src/alloy/java")
            assets.directories.add("src/module/assets")
            resources.directories.add("src/module/resources")
        }
        getByName("embed") {
            // Slim LSPatch -m payload: module runtime only
            java.directories.add("src/module/java")
            kotlin.directories.add("src/module/java")
            assets.directories.add("src/module/assets")
            resources.directories.add("src/module/resources")
        }
        // Unit tests cover Morphe B without a product flavor on the test classpath.
        getByName("test") {
            java.directories.add("src/morphe-b/java")
            kotlin.directories.add("src/morphe-b/java")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Shared module / hooks payload (all flavors including slim embed)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.coordinatorlayout)
    implementation(libs.material)
    implementation(libs.square.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.timber)
    // Legacy LSPosed stubs removed — Alloy/embed use libxposed API 102 (ADR 0008).
    // Do not compileOnly(fileTree libs/*.jar): that pulled LSPosed-api + fat lspatch into all flavors.
    compileOnly(libs.bcprov.jdk18on)
    "alloyCompileOnly"(libs.libxposed.api)
    "embedCompileOnly"(libs.libxposed.api)
    "alloyImplementation"(libs.libxposed.service)

    // Compose compiler plugin is applied project-wide; keep minimal runtime on all flavors.
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.runtime.android)

    // DexKit: packaged on alloy only (ADR 0006)
    "alloyImplementation"(libs.dexkit)
    "morpheCompileOnly"(libs.dexkit)
    "embedCompileOnly"(libs.dexkit)

    // dexlib2 rewriter for Morphe B (ADR 0007) — Morphe Manager only.
    "morpheImplementation"(libs.smali.dexlib2)
    "alloyCompileOnly"(libs.smali.dexlib2)
    "embedCompileOnly"(libs.smali.dexlib2)

    // LSPatch jar: packaged on morphe Manager only (ADR 0005).
    // Fat jar embeds checker-qual — drop the Maven copy on Morphe to avoid dex duplicates.
    "morpheImplementation"(fileTree("libs") { include("lspatch.jar") })
    "alloyCompileOnly"(fileTree("libs") { include("lspatch.jar") })
    "embedCompileOnly"(fileTree("libs") { include("lspatch.jar") })
    // lspatch.jar is a fat jar; drop overlapping Maven jars on Morphe dex merge.
    // Do not apply to *UnitTest* / *AndroidTest* — Robolectric needs ListenableFuture.
    configurations.configureEach {
        val n = name
        if (n.startsWith("morphe", ignoreCase = true) &&
            !n.contains("UnitTest", ignoreCase = true) &&
            !n.contains("AndroidTest", ignoreCase = true)
        ) {
            exclude(group = "org.checkerframework", module = "checker-qual")
            exclude(group = "com.google.code.findbugs", module = "jsr305")
            exclude(group = "org.jetbrains", module = "annotations")
            exclude(group = "com.google.guava", module = "guava")
            exclude(group = "com.google.guava", module = "failureaccess")
            exclude(group = "com.google.j2objc", module = "j2objc-annotations")
            exclude(group = "com.google.errorprone", module = "error_prone_annotations")
            exclude(group = "org.codehaus.mojo", module = "animal-sniffer-annotations")
        }
    }

    // Install / Play download tooling — Morphe only (Alloy has no Install tab)
    "morpheImplementation"(libs.gplayapi) {
        exclude(group = "com.google.code.gson", module = "gson")
    }

    val managerComposeBom = platform(libs.compose.bom)
    "morpheImplementation"(managerComposeBom)
    "alloyImplementation"(managerComposeBom)
    "morpheImplementation"(libs.androidx.material3)
    "alloyImplementation"(libs.androidx.material3)
    "morpheImplementation"(libs.androidx.ui.tooling.preview)
    "alloyImplementation"(libs.androidx.ui.tooling.preview)
    "morpheImplementation"(libs.androidx.ui.tooling)
    "alloyImplementation"(libs.androidx.ui.tooling)
    "morpheImplementation"(libs.androidx.material.icons.core)
    "alloyImplementation"(libs.androidx.material.icons.core)
    "morpheImplementation"(libs.androidx.material.icons.extended)
    "alloyImplementation"(libs.androidx.material.icons.extended)
    "morpheImplementation"(libs.androidx.activity.compose)
    "alloyImplementation"(libs.androidx.activity.compose)
    "morpheImplementation"(libs.androidx.navigation.compose)
    "alloyImplementation"(libs.androidx.navigation.compose)
    "morpheImplementation"(libs.coil.compose)
    "alloyImplementation"(libs.coil.compose)
    "morpheImplementation"(libs.coil.network.okhttp)
    "alloyImplementation"(libs.coil.network.okhttp)
    "morpheImplementation"(libs.coil.gif)
    "alloyImplementation"(libs.coil.gif)
    "morpheImplementation"(libs.compose.markdown)
    "alloyImplementation"(libs.compose.markdown)
    "morpheImplementation"(libs.plausible.android.sdk)
    "alloyImplementation"(libs.plausible.android.sdk)
    "morpheImplementation"(libs.fetch2)
    "morpheImplementation"(libs.fetch2okhttp)
    "morpheImplementation"(libs.rootbeer.lib)
    "alloyImplementation"(libs.rootbeer.lib)
    "morpheImplementation"(libs.zip.android) {
        artifact { type = "aar" }
    }
    "morpheImplementation"(libs.zipalign.java)
    "morpheImplementation"(libs.arsclib)

    testImplementation(libs.smali.dexlib2)
    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.runner)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testCompileOnly(libs.libxposed.api)
}

apply(from = rootProject.file("scripts/setup_lspatch.gradle.kts"))

fun getGitCommitHash(): String? {
    return try {
        val isGitRepo = providers.exec {
            commandLine("git", "rev-parse", "--is-inside-work-tree")
            isIgnoreExitValue = true
        }.result.get().exitValue == 0

        if (isGitRepo) {
            providers.exec {
                commandLine("git", "rev-parse", "--short", "HEAD")
            }.standardOutput.asText.get().trim()
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }
}

tasks.register("printVersionInfo") {
    doLast {
        val versionName = android.defaultConfig.versionName
        println("VERSION_INFO: GrindMod / Grindr++ v$versionName")
    }
}

base {
    val versionName = android.defaultConfig.versionName
    val sanitizedVersionName = (versionName ?: "").replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_')
    archivesName.set("gpp_v${sanitizedVersionName}")
}
