import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val candidateRoot = layout.projectDirectory.dir("../target/product")
layout.buildDirectory.set(candidateRoot.dir("app"))
subprojects {
    layout.buildDirectory.set(candidateRoot.dir(path.removePrefix(":").replace(':', '/')))
}

// Resolve the real production graphs, including transitive project dependencies.
// Only the shell and its presentation library belong in the APK.
val checkProductGraph = tasks.register("checkProductGraph") {
    val graphs = listOf("releaseCompileClasspath", "releaseRuntimeClasspath").map { name ->
        name to configurations.named(name).map { it.incoming.resolutionResult }
    }
    val report = candidateRoot.dir("graphs")
    doLast {
        report.asFile.mkdirs()
        for ((name, graph) in graphs) {
            val result = graph.get()
            check(result.allDependencies.none { it is org.gradle.api.artifacts.result.UnresolvedDependencyResult }) {
                "Unresolved dependency on $name"
            }
            val components = result.allComponents.map { it.id }
            report.file("$name.txt").asFile.writeText(components.map { it.displayName }.sorted().joinToString("\n", postfix = "\n"))
            val projects = components.filterIsInstance<org.gradle.api.artifacts.component.ProjectComponentIdentifier>()
            val rejected = projects.filter { it.projectPath !in setOf(":", ":core:designsystem") }
            check(rejected.isEmpty()) { "Business project in Android shell: $rejected" }
            check(components.filterIsInstance<ModuleComponentIdentifier>()
                .none { it.group.startsWith("androidx.navigation3") }) {
                "Retired navigation in Android shell"
            }
            // WorkManager owns its scheduling database. A second path to Room
            // (even the same selected version) would reintroduce app storage.
            val queue = ArrayDeque<ResolvedComponentResult>()
            val visited = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
            queue.add(result.rootComponent.get())
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (!visited.add(node.id)) continue
                val module = node.id as? ModuleComponentIdentifier
                if (module?.group == "androidx.work" && module.module == "work-runtime") continue
                check(module?.group != "androidx.room") { "Room outside WorkManager on $name: $module" }
                node.dependencies.filterIsInstance<ResolvedDependencyResult>()
                    .filterNot { it.isConstraint }.forEach { queue.add(it.selected) }
            }
            logger.lifecycle("Android shell $name projects: " + projects.map { it.projectPath }.sorted())
        }
    }
}

val bridge = tasks.register<Sync>("residentBridge") {
    from("../android/src") {
        for (part in listOf("NativeBinding", "ResidentSession", "ServiceConnections", "ModelBinding",
                "HttpChannel", "ConnectionVault", "OwnerVault", "LinuxPackageAssets", "AndroidLinuxPackages")) include("**/$part.java")
    }
    into(candidateRoot.dir("bridge"))
}
val original = layout.projectDirectory.dir("../../../app/src/main")
val originalViews = tasks.register<Sync>("originalViews") {
    from("../../../feature/settings/src/main/kotlin") {
        include("**/AppearanceScreen.kt")
    }
    from(original.dir("kotlin")) {
        include("**/DeviceList.kt", "**/DshFileDownload.kt", "**/integration/FloatingAssistantService.kt")
    }
    into(candidateRoot.dir("original-ui"))
}
val mobileInput = providers.gradleProperty("mobileInput")
val proxyInput = mobileInput.orNull?.let { file(it).resolve("assets") }?.takeIf { it.isDirectory }
val withNetwork = providers.gradleProperty("withNetwork").orNull == "true"
val releaseFloor = "0.0.38"
val productVersion = providers.gradleProperty("handoverVersion").orNull
val productCode = providers.gradleProperty("handoverCode").orNull?.toInt()
require((productVersion == null) == (productCode == null))
require(productVersion == null || productVersion.substringBeforeLast('.') == releaseFloor.substringBeforeLast('.'))
require(!withNetwork || proxyInput != null) { "Network builds require the verified network core." }
android {
    namespace = "com.henry.dalapp"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = if (productVersion == null) "com.henry.dalapp.localcandidate" else "com.henry.dalapp"
        minSdk = 26
        targetSdk = 37
        // Exact ABI set is selected and checked by android.ps1. Never silently
        // package only the host's installed targets or the AAR's other ABIs.
        mobileInput.orNull?.let { root ->
            val targets = providers.gradleProperty("mobileAbis").get().split(',')
            for (abi in targets) {
                require(file(root).resolve("lib/$abi/libdalapp_mobile.so").isFile) {
                    "Missing Android resident library: $abi"
                }
            }
            ndk.abiFilters.addAll(targets)
        }
        versionCode = productCode ?: 1
        versionName = productVersion ?: "0.0.1-local"
    }
    sourceSets.getByName("main") {
        kotlin.directories.add(file("src/chat/kotlin").absolutePath)
        kotlin.directories.add(file("src/data/kotlin").absolutePath)
        kotlin.directories.add(candidateRoot.dir("original-ui").asFile.absolutePath)
        res.directories.add(file("../../../feature/chat/src/main/res").absolutePath)
        res.directories.add(file("../../../feature/memory/src/main/res").absolutePath)
        res.directories.add(file("../../../feature/extensions/src/main/res").absolutePath)
        res.directories.add(file("../../../feature/environment/src/main/res").absolutePath)
        res.directories.add(file("../../../feature/providers/src/main/res").absolutePath)
        res.directories.add(file("../../../feature/settings/src/main/res").absolutePath)
        res.directories.add(file("src/providers/res").absolutePath)
        java.directories.add(candidateRoot.dir("bridge").asFile.absolutePath)
        res.directories.add(original.dir("res").asFile.absolutePath)
        assets.directories.add(original.dir("assets").asFile.absolutePath)
        assets.directories.add(file("../../../feature/chat/src/main/assets").absolutePath)
        if (!mobileInput.isPresent) java.directories.add(file("src/noBundle/java").absolutePath)
        mobileInput.orNull?.let { input ->
            jniLibs.directories.add(file(input).resolve("lib").absolutePath)
            java.directories.add(file(input).resolve("generated").absolutePath)
            val linux = file(input).resolve("candidate-input/apk/assets")
            if (linux.isDirectory) assets.directories.add(linux.absolutePath)
        }
    }
    sourceSets.getByName("release").res.directories.add(file("src/chat/res").absolutePath)
    if (withNetwork) sourceSets.getByName("release").manifest.srcFile("src/network/AndroidManifest.xml")
    if (proxyInput != null) {
        sourceSets.getByName("main").assets.directories.add(proxyInput.absolutePath)
    }
    buildTypes.getByName("release").signingConfig = null
    packaging.jniLibs {
        // The proxy must be extracted into nativeLibraryDir. Let AGP compress
        // the extracted libraries; direct-load packages still use stored entries.
        useLegacyPackaging = proxyInput != null
        keepDebugSymbols += "**/libdalapp_mobile.so"
        keepDebugSymbols += "**/libmihomo.so"
    }
    buildFeatures { compose = true }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}
tasks.named("preBuild") { dependsOn(checkProductGraph, bridge, originalViews) }
// JVM tests use the desktop bridge. android.ps1 -Product checks every Android ABI.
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
    constraints {
        // Keep the transitive AndroidX tracing pair on the provisioned Android version.
        implementation("androidx.tracing:tracing-ktx:2.0.5")
        testImplementation("androidx.tracing:tracing:2.0.5")
    }
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(project(":core:designsystem"))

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
    implementation(libs.jsch)
    implementation(libs.zxing.core)
    implementation(libs.bouncycastle.bcprov)
    implementation("org.yaml:snakeyaml:2.7")
    implementation("androidx.webkit:webkit:1.14.0")

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}

tasks.withType<Test>().configureEach {
    systemProperty("robolectric.graphicsMode", "NATIVE")
    if (gradle.startParameter.isOffline) {
        systemProperty("robolectric.offline", "true")
        systemProperty("robolectric.dependency.dir", providers.gradleProperty("androidTestRuntime").getOrElse("missing-local-android-runtime"))
    } else {
        systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        // Only the hosted build runs online. Each fork still owns a single JNI class loader.
        maxParallelForks = gradle.startParameter.maxWorkerCount
        // A restored test result would omit the receipt for this run's Linux backup.
        outputs.doNotCacheIf("Exercise the current JNI library and recovery fixture") { true }
    }
    val jni = layout.projectDirectory.dir("../target/jvm/release")
    inputs.file(jni.file("dalapp_mobile.dll"))
    systemProperty("java.library.path", jni.asFile.absolutePath)
    // The desktop library must be loaded by only one class loader per process.
    forkEvery = 1
    systemProperty("productPreview", candidateRoot.dir("previews").asFile.absolutePath)
    maxHeapSize = "900m"
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
