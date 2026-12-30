pluginManagement {
    repositories {
        google { content { includeGroupByRegex("com\\.android.*"); includeGroupByRegex("com\\.google.*"); includeGroupByRegex("androidx.*") } }
        mavenCentral()
        gradlePluginPortal()
    }
}
val hostedVerification = providers.gradleProperty("verifyCandidate").orNull == "true" &&
    providers.environmentVariable("GITHUB_ACTIONS").orNull == "true" &&
    providers.environmentVariable("RUNNER_ENVIRONMENT").orNull == "github-hosted"
check(gradle.startParameter.isOffline || hostedVerification) { "Use the provisioned Gradle cache in offline mode." }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../../gradle/libs.versions.toml")) } }
}

rootProject.name = "dalapp-android-local"
// The release application and its domain projects never enter this build.
include(":core:designsystem")
project(":core").projectDir = file("../../../core")
project(":core:designsystem").projectDir = file("design")
