plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Only presentation helpers used directly by the Android widgets.
val displayFiles = tasks.register<Sync>("displayFiles") {
    from(rootProject.file("../../../core/designsystem/src/main/kotlin")) {
        exclude("**/WorkspaceFileDelivery.kt", "**/FileDelivery.kt", "**/CommonComponents.kt")
    }
    from(rootProject.file("../../../core/model/src/main/kotlin")) {
        include("com/henry/dalapp/model/Appearance.kt",
                "com/henry/dalapp/agent/ImageFileFormat.kt")
    }
    into(layout.buildDirectory.dir("display"))
}
tasks.named("preBuild") { dependsOn(displayFiles) }

extensions.configure<com.android.build.api.dsl.LibraryExtension> {
    namespace = "com.henry.dalapp.designsystem"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main") {
        kotlin.directories.add(layout.buildDirectory.dir("display").get().asFile.absolutePath)
        val design = rootProject.file("../../../core/designsystem/src/main")
        res.directories.add(design.resolve("res").absolutePath)
    }
    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.ui)
    api(libs.androidx.ui.graphics)
    api(libs.androidx.ui.tooling.preview)
    api(libs.androidx.material3)
    api(libs.androidx.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
