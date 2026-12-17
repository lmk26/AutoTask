pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
rootProject.name = "AutoTask"
include(":app")
include(":hidden-apis")
include(":ui-automator")
include(":tasker-engine")
include(":shared-library")
include(":coroutine-ui-automator")
include(":ssl")
