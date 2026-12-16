// Root project settings. Think of this as Maven's aggregator pom.xml —
// it declares which modules exist. This is a single-module app.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "smsrelay"
include(":app")
