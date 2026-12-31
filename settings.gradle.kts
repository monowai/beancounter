pluginManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("io.gitlab.arturbosch.detekt") version "1.23.8"
    }
}

rootProject.name = "beancounter"

// Define projects in dependency order (this helps with build order)
include("test-offline")
include("jar-contracts")
include("jar-common")
include("jar-auth")
include("jar-client")
include("svc-data")
include("svc-position")
include("svc-event")
include("svc-admin")
include("svc-agent")
