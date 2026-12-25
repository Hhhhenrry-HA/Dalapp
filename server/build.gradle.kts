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
    sourceSets.getByName("test").kotlin.srcDir(rootProject.file("core/runtime/src/parityTest/kotlin"))
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

application {
    applicationName = "dalapp-server"
    mainClass.set("com.henry.dalapp.server.MainKt")
}

// Cross-compile the SSH relay at package time. No Go runtime or compiler is needed on the host.
val relaySource = layout.projectDirectory.file("bridge/main.go")
val nativeRelays = listOf("amd64", "arm64").map { arch ->
    val target = layout.buildDirectory.file("native-relay/dalapp-rpc-$arch").get().asFile
    tasks.register<Exec>("compileRelay${arch.replaceFirstChar { it.uppercaseChar() }}") {
        inputs.file(relaySource)
        outputs.file(target)
        environment("CGO_ENABLED", "0")
        environment("GOOS", "linux")
        environment("GOARCH", arch)
        environment("GOTOOLCHAIN", "local")
        environment("GOPROXY", "off")
        environment("GOWORK", "off")
        environment("GOENV", "off")
        environment("GOFLAGS", "")
        commandLine("go", "build", "-trimpath", "-buildvcs=false", "-ldflags=-s -w", "-o",
            target.absolutePath, relaySource.asFile.absolutePath)
    }
}

distributions.named("main") {
    contents { from(nativeRelays) { into("libexec") } }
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
