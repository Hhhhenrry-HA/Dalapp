import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.metro)
}

// The APK signature protects the exact installer bytes. No download URL comes from a model.
evaluationDependsOn(":server")

abstract class PackageServerAssets : DefaultTask() {
    @get:InputFile abstract val archive: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun copy() {
        val target = output.get().asFile
        target.deleteRecursively()
        target.mkdirs()
        archive.get().asFile.copyTo(target.resolve("dalapp-server.zip"))
    }
}

val serverAssets = tasks.register<PackageServerAssets>("packageServerAssets") {
    archive.set(project(":server").tasks.named<Zip>("distZip").flatMap { it.archiveFile })
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(serverAssets, PackageServerAssets::output)
    }
}

android {
    namespace = "com.henry.dalapp"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        val catalog = providers.gradleProperty("dalappCatalog").getOrElse("https://raw.githubusercontent.com/Hhhhenrry-HA/dsh-plugins/main/catalog.json")
        require(catalog.isEmpty() || catalog.matches(Regex("https://[a-zA-Z0-9.:-]+/[a-zA-Z0-9._/-]*catalog[.]json")))
        buildConfigField("String", "DALAPP_CATALOG", "\"$catalog\"")
        applicationId = "com.henry.dalapp"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("releaseVersionCode").orNull?.toInt() ?: 9
        versionName = providers.gradleProperty("releaseVersionName").orNull ?: "0.0.9"
    }

    signingConfigs {
        create("release") {
            val localPropertiesFile = rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                val props = Properties()
                localPropertiesFile.inputStream().use { props.load(it) }
                val storeFilePath = props.getProperty("storeFile")
                val storePasswordValue = props.getProperty("storePassword")
                val keyAliasValue = props.getProperty("keyAlias")
                val keyPasswordValue = props.getProperty("keyPassword")
                if (!storeFilePath.isNullOrBlank() &&
                    !storePasswordValue.isNullOrBlank() &&
                    !keyAliasValue.isNullOrBlank() &&
                    !keyPasswordValue.isNullOrBlank()
                ) {
                    storeFile = file(storeFilePath)
                    storePassword = storePasswordValue
                    keyAlias = keyAliasValue
                    keyPassword = keyPasswordValue
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (providers.gradleProperty("verifyUnsigned").orNull == "true") {
                null
            } else {
                signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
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
    implementation(project(":feature:remote"))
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
    implementation(libs.metrox.viewmodel.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
