import java.util.Properties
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

// Win32 bindings are compiled with the shared host but not shipped in the Linux SSH distribution.
val windowsRuntime = configurations.create("windowsRuntime")
val windowsClient = configurations.create("windowsClient") { isTransitive = false }
val desktopMain = "com.henry.dalapp.desktop.DesktopKt"
configurations.compileOnly { extendsFrom(windowsRuntime) }
configurations.testImplementation { extendsFrom(windowsRuntime) }

dependencies {
    windowsRuntime(libs.jna)
    windowsRuntime(libs.bouncycastle.bcpkix) { exclude(group = "org.bouncycastle", module = "bcprov-jdk18on") }
    // bcprov already ships via :core:environment. Do not package a second copy.
    compileOnly(libs.bouncycastle.bcprov)
    windowsClient(project(":desktop"))
    windowsClient(libs.zxing.core)
    implementation(project(":core:host"))
    runtimeOnly(libs.sqlite.jdbc)
    implementation(libs.okhttp) // DirectLlmClient exposes OkHttpClient in its constructor.
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Only the Windows installer consumes this layout. Never infer a redistributable JRE from the
// developer's active JDK (which may also contain private configuration or trust stores).
val windowsImage = tasks.register<Sync>("windowsImage") {
    val runtimeHome = providers.gradleProperty("windowsRuntimeHome")
    group = "distribution"
    description = "Assemble the Windows host and a supplied clean Windows x64 Java 21 runtime."
    into(layout.buildDirectory.dir("windows/image"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    into("lib") { from(tasks.jar, configurations.runtimeClasspath, windowsRuntime, windowsClient) }
    from(runtimeHome) {
        into("runtime")
        include("bin/**", "conf/**", "lib/**", "legal/**", "release", "LICENSE*", "NOTICE*")
    }
    doFirst {
        val jre = File(runtimeHome.orNull ?: error("Set -PwindowsRuntimeHome to a clean Windows Java 21 image"))
        require(jre.isAbsolute && jre.resolve("bin/javaw.exe").isFile && jre.resolve("bin/server/jvm.dll").isFile &&
            jre.resolve("lib/modules").isFile && jre.resolve("legal/java.base/LICENSE").isFile)
        val properties = Properties().apply { jre.resolve("release").inputStream().use(::load) }
        require(properties.getProperty("OS_NAME")?.trim('"') == "Windows" &&
            properties.getProperty("OS_ARCH")?.trim('"') in setOf("amd64", "x86_64") &&
            properties.getProperty("JAVA_VERSION")?.trim('"')?.substringBefore('.') == "21")
    }
}

tasks.register<JavaExec>("windowsImageTest") {
    group = "verification"
    description = "Exercise the bundled Windows host without installing it or using the real profile."
    dependsOn(windowsImage, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.henry.dalapp.server.WindowsImageSmoke")
    args(layout.buildDirectory.dir("windows/image").get().asFile.absolutePath, application.mainClass.get())
}

tasks.register<Exec>("windowsInstaller") {
    group = "distribution"
    description = "Build the per-user Windows MSI with WiX 5."
    val image = layout.buildDirectory.dir("windows/image")
    val source = layout.projectDirectory.file("windows/Dalapp.wxs")
    val output = layout.buildDirectory.file("distributions/Dalapp-x64.msi")
    val release = providers.gradleProperty("releaseVersionName").orElse("0.0.0").get()
    val compiler = providers.gradleProperty("windowsWix").orElse("wix").get()
    inputs.files(windowsImage, source)
    inputs.property("release", release)
    inputs.property("wix", compiler)
    outputs.file(output)
    inputs.property("desktop", desktopMain)
    inputs.property("host", application.mainClass)
    commandLine(compiler, "build", "-arch", "x64", "-d", "Version=$release", "-d", "Image=${image.get().asFile}",
        "-d", "Main=${application.mainClass.get()}", "-d", "Desktop=$desktopMain", "-pdbtype", "none", source.asFile, "-o", output.get().asFile)
}

tasks.register<Exec>("windowsInstallerTest") {
    group = "verification"
    description = "Verify MSI contents, user-scoped login and first launch without installing."
    dependsOn("windowsInstaller", "windowsImageTest")
    commandLine("powershell.exe", "-NoProfile", "-NonInteractive", "-File", layout.projectDirectory.file("windows/VerifyInstaller.ps1").asFile,
        "-Package", layout.buildDirectory.file("distributions/Dalapp-x64.msi").get().asFile,
        "-Image", layout.buildDirectory.dir("windows/image").get().asFile,
        "-MainClass", application.mainClass.get(), "-DesktopClass", desktopMain,
        "-Wix", providers.gradleProperty("windowsWix").orElse("wix").get())
}
