pluginManagement {
    repositories { google() ; mavenCentral() ; gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google() ; mavenCentral() }
}
rootProject.name = "fookeys"
include(":app")
