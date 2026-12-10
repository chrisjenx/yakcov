@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.kotlin.serialization)
}

// Android JVM bytecode target — per-channel via compose-releases.toml (see libs.versions.toml).
val jvmTargetVersion = libs.versions.jvmTarget.get()

// Compose 1.13 deprecates the value/onValueChange text fields (BasicTextField) in favour of
// TextFieldState, so from 1.13 the yakcov wrappers around that shape are deprecated too — and only
// from 1.13, since older Compose lines don't deprecate it. One common source set can't carry a
// conditional annotation (and Kotlin forbids a typealias to kotlin.Deprecated), so those
// declarations carry the internal marker `@TextFieldValueApi(...)`:
//  - Compose < 1.13: `src/textFieldValueApi/current` defines it as a source-only no-op.
//  - Compose >= 1.13: `deprecateTextFieldValueApi` copies every commonMain file that uses the marker
//    into a generated dir with the marker rewritten to `@Deprecated(` (its import blanked, so line
//    numbers match), and the originals are excluded. File names, and so JVM facades, are unchanged.
// See docs/decisions/textfieldstate.md.
val composeDeprecatesTextFieldValue: Boolean = libs.versions.compose.asProvider().get()
    .split('.', '-').let { (major, minor) -> major.toInt() > 1 || (major.toInt() == 1 && minor.toInt() >= 13) }
val textFieldValueMarker = "@TextFieldValueApi("
val commonMainKotlinPath: String = file("src/commonMain/kotlin").absolutePath + File.separator
val deprecateTextFieldValueApi = tasks.register<Sync>("deprecateTextFieldValueApi") {
    description = "Rewrites @TextFieldValueApi to @Deprecated for Compose 1.13+ channels."
    val marker = textFieldValueMarker
    from("src/commonMain/kotlin") {
        include { it.isDirectory || (it.name.endsWith(".kt") && it.file.readText().contains(marker)) }
    }
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("generated/textFieldValueApi/kotlin"))
    filter { line ->
        if (line.trim() == "import com.chrisjenx.yakcov.TextFieldValueApi") "" else line.replace(marker, "@Deprecated(")
    }
}

kotlin {
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    // Public API drift gate: `checkKotlinAbi` fails CI when the committed dump under
    // library/api/ doesn't match the current public surface; `updateKotlinAbi` regenerates it.
    //
    // `enabled` is set REFLECTIVELY, and it stays that way even though every channel now runs
    // Kotlin 2.4.21, where the reflective lookup finds nothing and no-ops (2.4 removed `enabled`
    // and `klib`; the block's mere presence auto-enables validation). Two opposite hazards make
    // the reflection the only form that is safe on both sides of that version line:
    //   - Naming `enabled` statically is a deprecation-level *error* on 2.4 — it fails this
    //     script's own compilation, taking every Gradle invocation with it.
    //   - An empty block is NOT a substitute on 2.3, where `enabled` still had to be set or
    //     `checkKotlinAbi` is SKIPPED — a gate that passes while validating nothing.
    // So the 4 lines below are currently inert, and are kept as the landmine guard for the day a
    // channel is pinned back to a 2.3.x Kotlin: an empty block would silently go vacuous instead.
    //
    // `klib` is not set at all: klib validation already defaults to on.
    //
    // Because both channels share one Kotlin, the committed dump is valid on every channel — so
    // `Checks-Api` (unmatrixed, running libs.versions.toml defaults) enforces a surface that
    // actually matches what each channel builds, and `release.yml`'s dry-run re-checks it. Pinning
    // a channel to a different Kotlin breaks that: each compiler emits a slightly different
    // surface (2.4 stops emitting the synthetic DefaultConstructorMarker bridge constructors 2.3
    // does), and the dump would have to be regenerated per channel or excluded per leg.
    //
    // Verified by mutation test on 2.4.10 (re-confirmed clean on 2.4.21) (add a public symbol; `checkKotlinAbi` must FAIL — it
    // does, in all three dumps) plus a clean control. Re-run that check after ANY edit here.
    //
    // Note: the `Checks-Api` job runs on ubuntu-latest, so the Apple entries in
    // library/api/library.klib.api are NOT actually validated — they pass by inference because
    // klib.keepUnsupportedTargets defaults to `true`. Common-API drift is still caught via the
    // js/wasmJs entries, which DO run on Linux.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        @Suppress("UNCHECKED_CAST")
        val enabledProperty = javaClass.methods
            .firstOrNull { it.name == "getEnabled" && it.parameterCount == 0 }
            ?.invoke(this) as? org.gradle.api.provider.Property<Boolean>
        enabledProperty?.set(true)
    }

    applyDefaultHierarchyTemplate()
    androidTarget {
        compilations.all {
            compileTaskProvider {
                compilerOptions {
                    jvmTarget.set(JvmTarget.fromTarget(jvmTargetVersion))
                    freeCompilerArgs.add("-Xjdk-release=${JavaVersion.toVersion(jvmTargetVersion)}")
                }
            }
        }
    }

    jvm()

    js {
        browser {
            testTask {
                useKarma {
                    //TODO use firefox
                    useChromeHeadless()
                }
            }
        }
        // Compose 1.12+ gates browser Compose UI tests on an executable binary so the
        // Skiko runtime can be bundled by webpack (CMP-4906). Harmless on older Compose.
        binaries.executable()
        useEsModules()
    }

    wasmJs {
        browser {
            testTask {
                useKarma {
                    //TODO use firefox
                    useChromeHeadless()
                }
            }
        }
        binaries.executable()
    }


    listOf(
        iosArm64(),
        iosSimulatorArm64()
    ).forEach {
        it.binaries.framework {
            baseName = "Yakcov"
        }
    }

    sourceSets {
        commonMain {
            if (composeDeprecatesTextFieldValue) {
                val marker = textFieldValueMarker
                val originals = commonMainKotlinPath
                kotlin.srcDir(deprecateTextFieldValueApi)
                // Drop only the ORIGINALS of the rewritten files (the copies live outside originals).
                kotlin.exclude { el ->
                    el.file.path.startsWith(originals) && !el.isDirectory &&
                        el.name.endsWith(".kt") && el.file.readText().contains(marker)
                }
            } else {
                kotlin.srcDir("src/textFieldValueApi/current/kotlin")
            }
        }
        commonMain.dependencies {
            // Change to compile only to not force consumers to bring in all compose dependencies
            compileOnly(libs.jetbrains.compose.runtime)
            compileOnly(libs.jetbrains.compose.foundation)
            compileOnly(libs.jetbrains.compose.material3)
            compileOnly(libs.jetbrains.compose.components.resources)
            compileOnly(libs.jetbrains.compose.ui.tooling.preview)
            compileOnly(libs.kotlinx.datetime)
            compileOnly(libs.kotlinx.serialization.core)
            compileOnly(libs.jetbrains.compose.runtime.saveable)
            compileOnly(libs.libphonenumber.kotlin)
        }

        commonTest.dependencies {
            // Implement for tests to run
            implementation(libs.jetbrains.compose.runtime)
            implementation(libs.jetbrains.compose.foundation)
            implementation(libs.jetbrains.compose.material3)
            implementation(libs.jetbrains.compose.components.resources)
            implementation(libs.jetbrains.compose.ui.tooling.preview)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.jetbrains.compose.runtime.saveable)
            implementation(libs.libphonenumber.kotlin)
            // Test Dependencies
            implementation(kotlin("test"))
            implementation(libs.jetbrains.compose.ui.test)
        }

        androidMain.dependencies {
            compileOnly(libs.jetbrains.compose.ui.tooling)
            compileOnly(libs.androidx.activityCompose)
            compileOnly(libs.androidx.startup.runtime)
        }

        androidUnitTest.dependencies {
            // Implement for tests to run
            implementation(libs.androidx.activityCompose)
            implementation(libs.androidx.startup.runtime)
            // Should pull down jvm target
            implementation(libs.libphonenumber.kotlin)
        }

        jvmMain.dependencies {
            implementation(compose.desktop.currentOs)
        }
        jvmTest.dependencies {
            implementation(compose.desktop.currentOs)
            // Classpath scanning for RuleRegistryGuardTest (rule-convention discovery guard)
            implementation(libs.classgraph)
        }

        jsMain.dependencies {
            compileOnly(libs.jetbrains.compose.html.core)
        }

        jsTest.dependencies {
            implementation(libs.jetbrains.compose.html.core)
        }

        iosMain.dependencies {
        }


    }


    //https://kotlinlang.org/docs/native-objc-interop.html#export-of-kdoc-comments-to-generated-objective-c-headers
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget> {
        compilations["main"].compileTaskProvider.configure {
            compilerOptions {
                freeCompilerArgs.add("-Xexport-kdoc")
            }
        }
    }
}

compose.resources {
    publicResClass = true
    generateResClass = always
}

// Compose 1.13+ unpacks the Skiko web runtime (skiko.mjs / skiko.wasm) from the *main*
// compilation's runtime classpath; 1.12 used its own detached configuration instead. Compose is
// compileOnly in main, so that classpath has no Skiko and the browser tests fail with
// "Can't resolve './skiko.mjs'". Feed Compose to the web targets' resolvable runtime classpaths
// only: the published `*RuntimeElements` extend the declared source-set buckets, not
// `*RuntimeClasspath`, so consumers still get no Compose dependency. Harmless on older Compose.
val composeWebRuntime = configurations.dependencyScope("composeWebRuntime")
dependencies {
    composeWebRuntime(libs.jetbrains.compose.foundation)
}
listOf("jsRuntimeClasspath", "wasmJsRuntimeClasspath").forEach { name ->
    configurations.named(name) { extendsFrom(composeWebRuntime.get()) }
}
// On js the unpacked runtime also lands in main's processed resources, which the klib packs
// (~3.5MB). Keep it out of the published artifact; the test compilation gets its own copy.
tasks.named<AbstractArchiveTask>("jsJar") { exclude("*skiko*") }

android {
    namespace = "com.chrisjenx.yakcov"
    compileSdk = 37

    defaultConfig {
        minSdk = 23
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets["main"].apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
        res.srcDirs("src/androidMain/res")
    }
    //https://developer.android.com/studio/test/gradle-managed-devices
    testOptions {
        targetSdk = 37
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(jvmTargetVersion)
        targetCompatibility = JavaVersion.toVersion(jvmTargetVersion)
    }
    buildFeatures {
        //enables a Compose tooling support in the AndroidStudio
        compose = true
    }
}

publishing {
    repositories {
        maven {
            name = "githubPackages"
            url = uri("https://maven.pkg.github.com/chrisjenx/yakcov")
            credentials(PasswordCredentials::class)
            // https://vanniktech.github.io/gradle-maven-publish-plugin/other/#configuring-the-repository
            // username is from: githubPackagesUsername or ORG_GRADLE_PROJECT_githubPackagesUsername
            // password is from: githubPackagesPassword or ORG_GRADLE_PROJECT_githubPackagesPassword
        }
    }
}

private val gitRevListTags = providers.exec {
    commandLine("git", "rev-list", "--tags", "--max-count=1")
}.standardOutput.asText.map { it.trim() }

private val gitCurrentTag = providers.exec {
    commandLine("git", "describe", "--tags", gitRevListTags.get())
}.standardOutput.asText.map { it.trim() }

// get git shortSha for version
private val gitSha = providers.exec { commandLine("git", "rev-parse", "--short", "HEAD") }
    .standardOutput.asText.map { it.trim() }

mavenPublishing {
    // Version priority: explicit publishVersion > git tag (release) > git tag + sha (dev)
    version = when {
        providers.gradleProperty("publishVersion").isPresent ->
            providers.gradleProperty("publishVersion").get()
        providers.systemProperty("release").isPresent || providers.gradleProperty("release").isPresent ->
            gitCurrentTag.get()
        else ->
            "${gitCurrentTag.get()}-${gitSha.get()}"
    }
    coordinates("com.chrisjenx.yakcov", "library", version = version.toString())
    publishToMavenCentral()
    signAllPublications()

    pom {
        name.set("Yakcov")
        description.set("Yet Another Kotlin COmpose Validation library")
        inceptionYear.set("2024")
        url.set("https://github.com/chrisjenx/yakcov/")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("chrisjenx")
                name.set("Chris Jenkins ")
                url.set("https://github.com/chrisjenx/")
            }
        }
        scm {
            url.set("https://github.com/chrisjenx/yakcov/")
            connection.set("scm:git:git://github.com/chrisjenx/yakcov.git")
            developerConnection.set("scm:git:ssh://git@github.com/chrisjenx/yakcov.git")
        }
    }
}
