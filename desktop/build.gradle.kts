import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { alias(libs.plugins.kotlin.jvm) }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

// The window compares this with the latest release. Only the release workflow supplies it.
providers.gradleProperty("releaseVersionName").orNull?.let { version ->
    tasks.jar { manifest { attributes("Implementation-Version" to version) } }
}

// The installer places the client next to the host. The window only calls its public pipe adapter.
dependencies {
    implementation(project(":core:host"))
    implementation(project(":server"))
    implementation(libs.zxing.core)
    // The Linux server distribution intentionally excludes native Windows dependencies.
    testRuntimeOnly(libs.jna)
    testImplementation(libs.junit)
}
