// Shared build logic for the root bundle and every module.
// Adapted from the BTA example mod template (bta-example-mod-8.0).

plugins {
	alias(libs.plugins.loom) apply false
}

val btaVersion = libs.versions.bta.get()
val btaChannel = libs.versions.btaChannel.get()
val javaVersion = libs.versions.java.get().toInt()
val modVersion = "${providers.gradleProperty("mod_version").get()}+$btaVersion"

allprojects {
	apply(plugin = "net.fabricmc.fabric-loom")
	apply(plugin = "java")

	group = providers.gradleProperty("mod_group").get()
	version = modVersion

	extensions.configure<net.fabricmc.loom.api.LoomGradleExtensionAPI> {
		val versionPath = (if (btaChannel == "nightly") "" else "v") + btaVersion
		customMinecraftMetadata.set("https://downloads.betterthanadventure.net/bta-client/$btaChannel/$versionPath/manifest.json")
	}

	repositories {
		mavenCentral()
		ivy("https://piston-data.mojang.com") {
			patternLayout { artifact("v1/[organisation]/[revision]/[module].jar") }
			metadataSources { artifact() }
		}
		maven("https://maven.fabricmc.net/") { name = "Fabric" }
		maven("https://maven.danygames2014.net/signalum") { name = "SignalumMavenMirror1" }
		maven("https://maven.thesignalumproject.net/infrastructure") { name = "SignalumMavenInfrastructure" }
		maven("https://maven.thesignalumproject.net/releases") { name = "SignalumMavenReleases" }
	}

	dependencies {
		"minecraft"("::$btaVersion")
		"implementation"(rootProject.libs.loader)
		"implementation"(rootProject.libs.halplibe)
		"compileOnly"(rootProject.libs.slf4jApi)
	}

	extensions.configure<JavaPluginExtension> {
		toolchain.languageVersion = JavaLanguageVersion.of(javaVersion)
		sourceCompatibility = JavaVersion.toVersion(javaVersion)
		targetCompatibility = JavaVersion.toVersion(javaVersion)
	}

	tasks.withType<JavaCompile>().configureEach {
		options.encoding = "UTF-8"
		options.release = javaVersion
	}

	tasks.named<ProcessResources>("processResources") {
		val resourceMap = mapOf(
			"version" to modVersion,
			"fabricloader" to rootProject.libs.versions.loader.get(),
			"halplibe" to rootProject.libs.versions.halplibe.get(),
			"java" to javaVersion.toString()
		)
		inputs.properties(resourceMap)
		filesMatching(listOf("fabric.mod.json", "*.mixins.json")) { expand(resourceMap) }
	}

	// Ship the licence in every jar (root bundle and each nested module).
	tasks.withType<Jar>().configureEach {
		from(rootProject.file("LICENSE")) { rename { "LICENSE_bluemap-bta" } }
	}

	// Removes outdated dependencies pulled in by BTA's manifest.json (same as the template).
	configurations.configureEach {
		exclude(group = "org.lwjgl.lwjgl")
		exclude(group = "net.java.jutils")
		exclude(group = "net.java.jinput")
		exclude(group = "net.sf.jopt-simple")
		exclude(group = "net.minecraft", module = "launchwrapper")
	}
}

// The root jar is the one users install: it nests every module jar.
dependencies {
	subprojects.forEach { "include"(project(it.path)) }
}
