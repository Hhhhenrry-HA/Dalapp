plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

val androidOutputs = layout.projectDirectory.dir("native/mobile/target/product")
subprojects {
    layout.buildDirectory.set(androidOutputs.dir(name))
}
