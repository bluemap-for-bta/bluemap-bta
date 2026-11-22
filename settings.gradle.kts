rootProject.name = providers.gradleProperty("mod_name").get()

pluginManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
		maven("https://maven.fabricmc.net") { name = "Fabric" }
		maven("https://maven.thesignalumproject.net/infrastructure") { name = "SignalumMavenInfrastructure" }
	}
}

// Each module is its own Fabric mod; the root project bundles them all into one jar.
include("registry-export")
