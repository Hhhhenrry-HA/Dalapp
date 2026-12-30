import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// No project/plugin from the product build: only the pinned version catalog is shared.
val prepared = layout.projectDirectory.dir(providers.gradleProperty("mobileInput").get())
layout.buildDirectory.set(layout.projectDirectory.dir("../target/gradle/build"))
android {
    namespace = "com.henry.dalapp.mobile"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = namespace
        minSdk = 26
        targetSdk = 37
        // AndroidX bundles additional ABIs; do not advertise a device without our resident.
        ndk.abiFilters.addAll(providers.gradleProperty("mobileAbis").get().split(','))
        versionCode = 1
        versionName = "0.0.1-isolated"
    }
    sourceSets.getByName("main") {
        manifest.srcFile("AndroidManifest.xml")
        java.directories.apply { clear(); add("src"); add(prepared.dir("generated").asFile.absolutePath) }
        kotlin.directories.apply { clear(); add("kotlin") }
        res.directories.apply { clear(); add("res") }
        jniLibs.directories.apply { clear(); add(prepared.dir("lib").asFile.absolutePath) }
        assets.directories.apply { clear(); add(prepared.dir("candidate-input/apk/assets").asFile.absolutePath) }
    }
    sourceSets.getByName("test").kotlin.directories.apply { clear(); add("../tests/android") }
    buildFeatures { compose = true }
    buildTypes.getByName("release") {
        isMinifyEnabled = false
        proguardFiles(
            getDefaultProguardFile("proguard-android-optimize.txt"),
            "proguard-rules.pro",
        )
        signingConfig = null
    }
    packaging.jniLibs {
        useLegacyPackaging = false
        keepDebugSymbols += "**/libdalapp_mobile.so"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}
androidComponents.beforeVariants { variant ->
    variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable =
        variant.buildType == "release"
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // Keep WorkManager's database and lifecycle artifacts aligned with the existing catalog.
    constraints {
        implementation(libs.androidx.room.runtime)
        implementation(libs.androidx.core.ktx)
        val tracing = "2.0.5"
        implementation("androidx.tracing:tracing-ktx:$tracing")
        testImplementation("androidx.tracing:tracing:$tracing")
        implementation("androidx.lifecycle:lifecycle-service:${libs.versions.lifecycle.get()}")
    }
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.material3)
    implementation(libs.kotlinx.coroutines.android)
    // Parse untrusted HTML into a small set of static elements before WebView sees it.
    implementation(libs.jsoup)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing,-options,-classfile", "-Werror"))
}
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.offline", "true")
    // JPEG bounds must come from the actual codec. Use one graphics mode for the
    // whole sandbox: two Robolectric class loaders cannot load the same JNI DLL.
    systemProperty("robolectric.graphicsMode", "NATIVE")
    systemProperty("robolectric.dependency.dir", providers.gradleProperty("androidTestRuntime").getOrElse("missing-local-android-runtime"))
    val desktopJni = layout.projectDirectory.dir("../target/jvm/release")
    inputs.file(desktopJni.file("dalapp_mobile.dll"))
    systemProperty("java.library.path", desktopJni.asFile.absolutePath)
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
