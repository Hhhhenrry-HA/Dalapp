import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

application {
    applicationName = "dalapp-server"
    mainClass.set("com.henry.dalapp.server.MainKt")
}

tasks.distZip { archiveFileName.set("dalapp-server.zip") }

// Test the launcher and runtime dependencies that the phone actually ships, not the test classpath.
val serverArchive = tasks.distZip.flatMap { it.archiveFile }
tasks.test {
    inputs.file(serverArchive)
    systemProperty("dalapp.test.archive", serverArchive.get().asFile.absolutePath)
}

dependencies {
    implementation(project(":core:host"))
    runtimeOnly(libs.sqlite.jdbc)
    implementation(libs.okhttp) // DirectLlmClient exposes OkHttpClient in its constructor.
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
