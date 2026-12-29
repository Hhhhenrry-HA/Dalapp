import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.metro)
}

val candidateRoot = layout.projectDirectory.dir("../target/product")
layout.buildDirectory.set(candidateRoot.dir("app"))
subprojects {
    layout.buildDirectory.set(candidateRoot.dir(path.removePrefix(":").replace(':', '/')))
}

// Stage the original Kotlin sources underneath the isolated build output.
// Fail on upstream drift instead of silently dropping any part of the wiring.
// No release app evaluation, edits to the checkout, Git index, or worktree.
abstract class CandidateKotlin : Sync() {
    @get:Inject abstract val runner: ExecOperations
}
val modules = listOf("core/runtime", "core/data", "feature/providers", "feature/chat", "app")
val sourceRoot = candidateRoot.dir("sources")
val overlay = layout.projectDirectory.file("assistant-models.patch")
val originalKotlin = tasks.register<CandidateKotlin>("originalKotlin") {
    inputs.file(overlay)
    from("../../..") {
        for (module in modules) include("$module/src/main/kotlin/**/*.kt")
        exclude("**/ProvidersViewModel.kt")
        filter(mapOf("eol" to org.apache.tools.ant.filters.FixCrLfFilter.CrLf.newInstance("lf")),
            org.apache.tools.ant.filters.FixCrLfFilter::class.java)
    }
    into(sourceRoot)
    doLast {
        runner.exec {
            workingDir(sourceRoot)
            environment("GIT_CEILING_DIRECTORIES", sourceRoot.asFile.parentFile.absolutePath)
            commandLine("git", "apply", "--no-index", "--whitespace=error", overlay.asFile)
        }
    }
}
for (module in modules - "app") {
    project(":" + module.replace('/', ':')) {
        pluginManager.withPlugin("com.android.library") {
            extensions.configure<com.android.build.api.dsl.LibraryExtension> {
                sourceSets.getByName("main").apply {
                    kotlin.directories.apply {
                        clear()
                        add(sourceRoot.dir("$module/src/main/kotlin").asFile.absolutePath)
                        if (module == "feature/chat") add(rootProject.file("src/chat/kotlin").absolutePath)
                        if (module == "core/data") add(rootProject.file("src/data/kotlin").absolutePath)
                    }
                    if (module == "feature/providers") res.directories.add(rootProject.file("src/providers/res").absolutePath)
                }
                if (module == "feature/chat") {
                    sourceSets.getByName("release").res.directories.add(rootProject.file("src/chat/res").absolutePath)
                }
            }
            tasks.named("preBuild") { dependsOn(originalKotlin) }
        }
    }
}

project(":core:runtime") {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            sourceSets.getByName("main").kotlin.setSrcDirs(listOf(sourceRoot.dir("core/runtime/src/main/kotlin").asFile))
        }
        tasks.named("compileKotlin") { dependsOn(originalKotlin) }
    }
}

val bridge = tasks.register<Sync>("residentBridge") {
    from("../android/src") {
        for (part in listOf("NativeBinding", "ResidentSession", "ServiceConnections", "ModelBinding",
                "HttpChannel", "ConnectionVault", "OwnerVault")) include("**/$part.java")
    }
    into(candidateRoot.dir("bridge"))
}
val original = layout.projectDirectory.dir("../../../app/src/main")
android {
    namespace = "com.henry.dalapp"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "com.henry.dalapp.localcandidate"
        minSdk = 26
        targetSdk = 37
        ndk.abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
        versionCode = 1
        versionName = "0.0.1-local"
        buildConfigField("String", "MIHOMO_VERSION", "\"\"")
        buildConfigField("String", "DALAPP_CATALOG", "\"\"")
    }
    sourceSets.getByName("main") {
        manifest.srcFile(original.file("AndroidManifest.xml"))
        kotlin.directories.add(sourceRoot.dir("app/src/main/kotlin").asFile.absolutePath)
        java.directories.add(candidateRoot.dir("bridge").asFile.absolutePath)
        res.directories.add(original.dir("res").asFile.absolutePath)
        assets.directories.add(original.dir("assets").asFile.absolutePath)
        providers.gradleProperty("mobileInput").orNull?.let { input ->
            jniLibs.directories.add(file(input).resolve("lib").absolutePath)
        }
    }
    sourceSets.getByName("release").kotlin.directories.add(original.dir("../release/kotlin").asFile.absolutePath)
    buildTypes.getByName("release").signingConfig = null
    packaging.jniLibs {
        useLegacyPackaging = false
        keepDebugSymbols += "**/libdalapp_mobile.so"
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}
tasks.named("preBuild") { dependsOn(originalKotlin, bridge) }
// JVM tests use the desktop bridge. The Android package must have both
// Android libraries built and checked by android.ps1 -Product.
val mobileInput = providers.gradleProperty("mobileInput")
tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst {
        check(mobileInput.isPresent) { "Build the original Android candidate with android.ps1 -Product." }
    }
}
androidComponents.beforeVariants { variant ->
    if (variant.buildType != "release") variant.enable = false
    else variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(project(":core:model"))
    implementation(project(":core:llm"))
    implementation(project(":core:runtime"))
    implementation(project(":core:environment"))
    implementation(project(":core:data"))
    implementation(project(":core:designsystem"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:providers"))
    implementation(project(":feature:memory"))
    implementation(project(":feature:extensions"))
    implementation(project(":feature:environment"))
    implementation(project(":feature:settings"))
    implementation(project(":dsh-client"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation("org.yaml:snakeyaml:2.7")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation(libs.metrox.viewmodel.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

tasks.withType<Test>().configureEach {
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.graphicsMode", "NATIVE")
    systemProperty("robolectric.dependency.dir", providers.gradleProperty("androidTestRuntime").getOrElse("missing-local-android-runtime"))
    val jni = layout.projectDirectory.dir("../target/jvm/release")
    inputs.file(jni.file("dalapp_mobile.dll"))
    systemProperty("java.library.path", jni.asFile.absolutePath)
    // The desktop library must be loaded by only one class loader per process.
    forkEvery = 1
    systemProperty("productPreview", candidateRoot.dir("previews").asFile.absolutePath)
    maxHeapSize = "900m"
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
