import java.nio.file.Files
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val productRoot = layout.buildDirectory.get().dir("..")

// Resolve the real production graphs, including transitive project dependencies.
// Only the shell and its presentation library belong in the APK.
val checkProductGraph = tasks.register("checkProductGraph") {
    val graphs = listOf("releaseCompileClasspath", "releaseRuntimeClasspath").map { name ->
        name to configurations.named(name).map { it.incoming.resolutionResult }
    }
    val report = productRoot.dir("graphs")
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
            val rejected = projects.filter { it.projectPath !in setOf(":app", ":design") }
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

val mobileInput = providers.gradleProperty("mobileInput")
// android.ps1 generates only the Linux asset index. Do not compile extra
// Java or Kotlin from the staging tree alongside the product sources.
val catalogPath = "com/henry/dalapp/mobile/LinuxAssetCatalog.java"
val proxyInput = mobileInput.orNull?.let { file(it).resolve("assets") }?.takeIf { it.isDirectory }
val withNetwork = providers.gradleProperty("withNetwork").orNull == "true"
val productVersion = providers.gradleProperty("releaseVersionName").orNull
val productCode = providers.gradleProperty("releaseVersionCode").orNull?.toInt()
val appId = "com.henry.dalapp"
require((productVersion == null) == (productCode == null))
require(!withNetwork || proxyInput != null) { "Network builds require the verified network core." }
android {
    namespace = appId
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = appId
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
        versionCode = productCode
        versionName = productVersion
    }
    sourceSets.getByName("main") {
        kotlin.directories.add(file("src/chat/kotlin").absolutePath)
        kotlin.directories.add(file("src/data/kotlin").absolutePath)
        res.directories.add(file("src/providers/res").absolutePath)
        java.directories.add(file("../android/src").absolutePath)
        if (!mobileInput.isPresent) java.directories.add(file("src/noBundle/java").absolutePath)
        mobileInput.orNull?.let { input ->
            jniLibs.directories.add(file(input).resolve("lib").absolutePath)
            val generated = file(input).resolve("generated")
            val catalog = generated.resolve(catalogPath).toPath()
            require(Files.isRegularFile(catalog) && Files.walk(generated.toPath()).use { paths ->
                paths.allMatch { !Files.isSymbolicLink(it) && (Files.isDirectory(it) || it == catalog) }
            }) {
                "Expected only the Linux asset catalog in generated mobile sources."
            }
            java.directories.add(generated.absolutePath)
            val linux = file(input).resolve("candidate-input/apk/assets")
            if (linux.isDirectory) assets.directories.add(linux.absolutePath)
        }
    }
    sourceSets.getByName("release").res.directories.add(file("src/chat/res").absolutePath)
    if (withNetwork) sourceSets.getByName("release").manifest.srcFile("src/network/AndroidManifest.xml")
    if (proxyInput != null) {
        sourceSets.getByName("main").assets.directories.add(proxyInput.absolutePath)
    }
    buildTypes.getByName("release") {
        signingConfig = null
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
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
tasks.named("preBuild") { dependsOn(checkProductGraph) }
// The UI compile check needs no binaries; APKs use the inputs staged by android.ps1.
tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst {
        val input = mobileInput.orNull?.let { file(it) }
        val linux = input?.resolve("candidate-input/apk/assets/dalapp-host-linux")
        check(input != null && productVersion != null && linux != null &&
            listOf("manifest.json", "dalapp-host-linux-amd64", "dalapp-host-linux-arm64").all { linux.resolve(it).isFile } &&
            input.resolve("generated").resolve(catalogPath).isFile) {
            "Use android.ps1 with the release version and verified native inputs."
        }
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
    implementation(project(":design"))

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
    systemProperty("productPreview", productRoot.dir("previews").asFile.absolutePath)
    maxHeapSize = "900m"
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
