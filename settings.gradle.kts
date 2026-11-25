rootProject.name = providers.gradleProperty("mod_name").get()

pluginManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
		maven("https://maven.fabricmc.net") { name = "Fabric" }
		maven("https://maven.thesignalumproject.net/infrastructure") { name = "SignalumMavenInfrastructure" }
	}
}

// The BlueMap fork is built from source. It includes the BlueMapAPI and BlueNBT forks itself.
includeBuild("../bluemap") {
	dependencySubstitution {
		substitute(module("de.bluecolored:bluemap-common")).using(project(":common"))
	}
}

// Each module is its own Fabric mod; the root project bundles them all into one jar.
include("engine")
include("server")
include("registry-export")
include("exporter")
