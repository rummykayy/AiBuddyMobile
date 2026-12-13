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

rootProject.name = "BuddyMobileAI"

include(":app")

include(":core:common")
include(":core:database")
include(":core:network")
include(":core:security")

include(":features:onboarding")
include(":features:dashboard")
include(":features:pairing")
include(":features:conversation")
include(":features:models")
include(":features:memory")
include(":features:settings")
include(":features:subscription")

include(":ai-runtime:model-manager")
include(":ai-runtime:inference-engine")
include(":ai-runtime:inference-scheduler")
include(":ai-runtime:conversation-engine")
include(":ai-runtime:audio-engine")

include(":robot-connectivity:ble")
include(":robot-connectivity:wifi")
include(":robot-connectivity:websocket")
include(":robot-connectivity:protocol")

include(":llama-jni")
