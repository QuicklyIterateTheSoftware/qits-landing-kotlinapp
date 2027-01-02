// The app. Three Gradle properties are the only platform values it reads; the android-app
// archetype passes all three on every call:
//   qits.domain       the estate's domain ($QITS_DOMAIN), into BuildConfig.QITS_DOMAIN
//   qits.versionName  the release version; "qa" in QA
//   qits.versionCode  whole minutes from 2026-01-01T00:00Z to the release time; 1 in QA
// A local build without them gets the defaults below.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val qitsDomain: String = providers.gradleProperty("qits.domain").orNull?.takeIf { it.isNotBlank() } ?: "localhost"
val qitsVersionName: String = providers.gradleProperty("qits.versionName").orNull?.takeIf { it.isNotBlank() } ?: "dev"
val qitsVersionCode: Int = providers.gradleProperty("qits.versionCode").orNull?.takeIf { it.isNotBlank() }?.let {
    it.toIntOrNull()?.takeIf { code -> code > 0 } ?: throw GradleException("qits.versionCode '$it' is no positive whole number")
} ?: 1

android {
    namespace = "eu.wohlben.qits.landing"
    // The API level ci-slot installs (platforms;android-37.0).
    compileSdk = 37
    // The build-tools ci-slot installs (ANDROID_BUILD_TOOLS_VERSION). Its SDK is read-only, so AGP
    // cannot fetch the default it would otherwise pick (36.0.0) and the build fails.
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "eu.wohlben.qits.landing"
        minSdk = 29
        targetSdk = 37
        versionCode = qitsVersionCode
        versionName = qitsVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "QITS_DOMAIN", "\"$qitsDomain\"")
    }

    buildTypes {
        // No signingConfig: assembleRelease leaves app-release-unsigned.apk, which the archetype
        // copies to app-release.apk and the platform's `sign apk` step signs.
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The fakes both kinds of tests use: the tunnel core and the estate behind it.
    sourceSets {
        listOf("test", "androidTest").forEach { getByName(it).kotlin.directories.add("src/sharedTest/kotlin") }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.webkit)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.zxing.android.embedded)

    // The tunnel core: a gomobile .aar whose pom says <packaging>aar</packaging> and carries no
    // Gradle module metadata, so the artifact type is named.
    implementation(variantOf(libs.qits.network.access.tunnel) { artifactType("aar") })
    // Shared QITS Android integration library (self-update, agents, Voice Live, pitch capture/overlays, Refiner Work).
    implementation(variantOf(libs.qits.integrations.android) { artifactType("aar") })

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.pact.consumer.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)

    // The instrumented tests (app/src/androidTest, JUnit 4), run by the release's emulator step.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
    // The empty activity the Compose tests draw into.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// JUnit 5 for the JVM unit tests (testDebugUnitTest); their XML lands in
// build/test-results/testDebugUnitTest, where the archetype collects it. The pact consumer tests
// write pacts/qits-landing-kotlinapp_<provider>.json at the repository root, which is committed.
val pactsDir: String = rootProject.layout.projectDirectory.dir("pacts").asFile.absolutePath
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("pact.rootDir", pactsDir)
    systemProperty("pact_do_not_track", "true")
    // A pact is rewritten whole on every run, not merged with what a previous run left.
    systemProperty("pact.writer.overwrite", "true")
    // pact-jvm names the file <consumer>-<provider>.json; the platform packs <consumer>_<provider>.json.
    doLast {
        val prefix = "qits-landing-kotlinapp-"
        File(pactsDir).listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".json") }?.forEach { f ->
            val target = File(f.parentFile, "qits-landing-kotlinapp_" + f.name.removePrefix(prefix))
            target.delete()
            if (!f.renameTo(target)) throw GradleException("cannot rename ${f.name} to ${target.name}")
        }
    }
}
