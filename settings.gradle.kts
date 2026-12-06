pluginManagement {
    repositories {
        google()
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

rootProject.name = "homecam"

// :core is pure JVM and must stay free of Android dependencies — it holds the wire
// protocol, crypto and state machines so they are testable without an emulator.
include(":core")
include(":app")

// A private door-lock driver module is optional: public builds, and CI, run without it.
val lockDriverDir: String? = providers.gradleProperty("homecam.lockDriverDir").orNull
    ?: file("local.properties").takeIf { it.isFile }?.let { f ->
        java.util.Properties().apply { f.inputStream().use(::load) }.getProperty("homecam.lockDriverDir")
    }
if (lockDriverDir != null) {
    include(":lockdriver")
    project(":lockdriver").projectDir = file(lockDriverDir)
}
