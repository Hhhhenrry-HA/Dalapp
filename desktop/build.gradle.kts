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

// Use the same artwork as the Start menu shortcut, including before the host is connected.
tasks.processResources {
    from(rootProject.file("docs/icon.png")) { into("com/henry/dalapp/desktop") }
}

// The installer places the client next to the host. The window only calls its public pipe adapter.
dependencies {
    implementation(project(":core:host"))
    implementation(project(":server"))
    implementation(libs.zxing.core)
    implementation(libs.jna) // Already bundled in the Windows image; also used for taskbar identity.
    testImplementation(libs.junit)
}
