import java.time.Duration
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val enableAppleTargets = providers.gradleProperty("enableAppleTargets").orNull == "true"

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // A second host target keeps common code genuinely multiplatform-testable while
    // Apple framework linking and vendor integration remain behind the iOS gate.
    jvm("portability") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // Apple targets are opt-in so the Android/Linux build remains usable while
    // the framework is compiled and linked from Xcode on macOS.
    if (enableAppleTargets) {
        // No iosX64 (Intel simulator): Compose Multiplatform 1.13 stopped publishing it.
        iosArm64 {
            binaries.framework {
                baseName = "CyanBridgeShared"
                // embedAndSignAppleFrameworkForXcode copies the framework into the app's
                // Frameworks/ folder; a static archive there makes device installs fail.
                isStatic = false
            }
        }
        iosSimulatorArm64 {
            binaries.framework {
                baseName = "CyanBridgeShared"
                isStatic = false
            }
        }

    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            // Locks for common code: JVM monitors on Android, re-entrant native locks on iOS.
            implementation(libs.kotlinx.atomicfu)
            // api: the shared AI clients expose JsonObject (relay capabilities, model replies).
            api(libs.kotlinx.serialization.json)
            // Explicit coordinates: the plugin's compose.* accessors are deprecated, and material3 is
            // versioned separately from the plugin since 1.9.
            implementation(libs.jetbrains.compose.runtime)
            implementation(libs.jetbrains.compose.foundation)
            implementation(libs.jetbrains.compose.material3)
            implementation(libs.jetbrains.compose.ui)
            implementation(libs.jetbrains.compose.material.icons.extended)
            implementation(libs.jetbrains.compose.components.resources)
            // The app database (Room KMP). Android keeps the framework SQLite through Room's
            // open helper; other targets use the bundled SQLite driver.
            api(libs.androidx.room.runtime)
            // Screen state holders shared by the Android and iOS hosts.
            api(libs.jetbrains.lifecycle.viewmodel)
            implementation(libs.jetbrains.lifecycle.viewmodel.compose)
        }
        androidMain.dependencies {
            // Keystore-backed storage for secure preference files (API keys, account tokens).
            // The app ships the library with the Tink version it resolves.
            compileOnly("androidx.security:security-crypto:1.1.0-alpha06")
        }
        getByName("portabilityTest").dependencies {
            implementation(libs.androidx.sqlite.bundled)
        }
        if (enableAppleTargets) {
            iosMain.dependencies {
                implementation(libs.androidx.sqlite.bundled)
            }
            // Compose UI tests ported from app/src/androidTest; they run on the iOS simulator
            // (iosSimulatorArm64Test), see docs/IOS_SIMULATOR_TESTS.md.
            iosTest.dependencies {
                implementation(libs.jetbrains.compose.ui.test)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// iosSimulatorArm64Test boots this simulator itself (standalone) and runs commonTest + iosTest on it.
// Pick another one with -PiosSimulatorDevice="iPhone 17e" or a simulator UDID.
if (enableAppleTargets) {
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
        device.set(providers.gradleProperty("iosSimulatorDevice").orElse("iPhone 18 Pro"))
    }
}

// Room's code generator runs per target; never on commonMain metadata.
dependencies {
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspPortability", libs.androidx.room.compiler)
    if (enableAppleTargets) {
        add("kspIosArm64", libs.androidx.room.compiler)
        add("kspIosSimulatorArm64", libs.androidx.room.compiler)
    }
}

// Compiles the iOS targets without linking. Kotlin/Native cross-compiles Apple klibs on Linux,
// so this catches JVM-only APIs in commonMain before macOS CI does (see docs/refactor/IOS_BUILD.md).
tasks.register("iosCompileCheck") {
    group = "verification"
    description = "Compiles the shared module's iOS main and test sources (needs -PenableAppleTargets=true)."
    if (enableAppleTargets) {
        dependsOn(
            "compileKotlinIosSimulatorArm64",
            "compileKotlinIosArm64",
            "compileTestKotlinIosSimulatorArm64",
        )
    } else {
        doFirst {
            throw GradleException("iosCompileCheck needs -PenableAppleTargets=true")
        }
    }
}

compose.resources {
    packageOfResClass = "com.fersaiyan.cyanbridge.shared.generated.resources"
    publicResClass = true
}

android {
    namespace = "com.fersaiyan.cyanbridge.shared"
    // Compose 1.13 / Material 3 1.5 libraries require compile SDK 37.1.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Shared code logs through android.util.Log on Android; let host unit tests use the stubs.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// A deadlocked test must fail its task instead of hanging the build indefinitely.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(30))
}
