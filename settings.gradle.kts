pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

val hostedVerification = providers.gradleProperty("verifyAndroid").orNull == "true" &&
    providers.environmentVariable("GITHUB_ACTIONS").orNull == "true" &&
    providers.environmentVariable("RUNNER_ENVIRONMENT").orNull == "github-hosted"
check(gradle.startParameter.isOffline || hostedVerification) { "Use the provisioned Gradle cache in offline mode." }

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "dalapp"
include(":app", ":design")
project(":app").projectDir = file("native/mobile/product")
project(":design").projectDir = project(":app").projectDir.resolve("design")
