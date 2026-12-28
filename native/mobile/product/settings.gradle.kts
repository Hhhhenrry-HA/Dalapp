pluginManagement {
    repositories {
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("com\\.google.*"); includeGroupByRegex("androidx.*") } }
        mavenCentral()
        gradlePluginPortal()
    }
}
check(gradle.startParameter.isOffline) { "Use the provisioned Gradle cache in offline mode." }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../../gradle/libs.versions.toml")) } }
}

rootProject.name = "dalapp-android-local"
// Reuse the real Android library projects. Do not evaluate the release app
// (signing, downloads, server distribution), desktop or server builds.
val productRoot = file("../../..")
for ((group, modules) in mapOf(
    "core" to listOf("model", "llm", "runtime", "environment", "host", "data", "designsystem"),
    "feature" to listOf("chat", "providers", "memory", "extensions", "environment", "settings"),
)) {
    include(":$group")
    project(":$group").projectDir = productRoot.resolve(group)
    modules.forEach { include(":$group:$it") }
}
include(":dsh-client")
project(":dsh-client").projectDir = productRoot.resolve("dsh-client")
