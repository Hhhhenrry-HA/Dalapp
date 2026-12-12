import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

// 连真实 DSH 实例的验证测试默认跳过；设置 DSH_VERIFY_URL 等环境变量后才运行（见 docs/dev/DSH_REMOTE.md 第 3 节）。
tasks.withType<Test>().configureEach {
    listOf("DSH_VERIFY_URL", "DSH_VERIFY_COOKIE", "DSH_VERIFY_MODEL", "DSH_VERIFY_OUT").forEach { key ->
        System.getenv(key)?.let { environment(key, it) }
    }
    inputs.property("dshVerifyUrl", System.getenv("DSH_VERIFY_URL") ?: "")
}
