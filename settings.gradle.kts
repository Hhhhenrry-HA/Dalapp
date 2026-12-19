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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "dalapp"
include(":core:model")
include(":core:llm")
include(":core:runtime")
include(":core:environment")
include(":core:host")
include(":server")
include(":core:data")
include(":core:designsystem")
include(":feature:chat")
include(":feature:providers")
include(":feature:memory")
include(":feature:extensions")
include(":feature:environment")
include(":feature:settings")
include(":feature:remote")
include(":dsh-client")
include(":app")
