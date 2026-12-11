// Shared build logic for the root bundle and every module.
// Adapted from the BTA example mod template (bta-example-mod-8.0).

plugins {
	alias(libs.plugins.loom) apply false
	alias(libs.plugins.shadow) apply false
}

val btaVersion = libs.versions.bta.get()
val btaChannel = libs.versions.btaChannel.get()
val javaVersion = libs.versions.java.get().toInt()
val modVersion = "${providers.gradleProperty("mod_version").get()}+$btaVersion"

// Packages relocated into bluemapbta.shadow.* in the shipped jar. The engine module bundles these;
// modules that call the engine relocate their own references with the same list (applyBlueMapRelocations).
// jpountz: lz4's native library is found by a path derived from the (relocated) package name; if lz4 ever uses a literal
// path, it silently falls back to the slow pure-Java version.
// Not relocated, because BlueMapAPI exposes them to other mods: de.bluecolored.bluemap.api,
// com.flowpowered.math (nested jar) and com.google.gson (BTA's own copy).
val blueMapRelocations = mapOf(
	"de.bluecolored.bluemap" to "bluemap",
	"de.bluecolored.bluenbt" to "bluenbt",
	"de.bluecolored.bluecommands" to "bluecommands",
	"net.kyori" to "adventure",
	"io.airlift" to "airlift",
	"com.github.benmanes.caffeine" to "caffeine",
	"com.google.errorprone" to "errorprone",
	"org.spongepowered.configurate" to "configurate",
	"io.leangen.geantyref" to "geantyref",
	"net.jpountz" to "jpountz"
)
extra["applyBlueMapRelocations"] = { task: com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar ->
	blueMapRelocations.forEach { (from, to) ->
		task.relocate(from, "bluemapbta.shadow.$to") {
			if (from == "de.bluecolored.bluemap") exclude("de.bluecolored.bluemap.api.**")
		}
	}
}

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
		// BlueCommands (a BlueMap dependency); same repository the BlueMap fork uses.
		maven("https://repo.bluecolored.de/releases") {
			name = "BlueColored"
			content { includeGroupByRegex("de\\.bluecolored.*") }
		}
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
			"bta" to btaVersion,
			"java" to javaVersion.toString()
		)
		inputs.properties(resourceMap)
		filesMatching(listOf("fabric.mod.json", "*.mixins.json")) { expand(resourceMap) }
	}

	// Ship the licence in every jar (root bundle and each nested module).
	tasks.withType<Jar>().configureEach {
		from(rootProject.file("LICENSE")) { rename { "LICENSE_bluemap-bta" } }
	}

	// Licence notices for what the shipped jars bundle: MIT text of BlueMap, THIRD_PARTY_NOTICES and the licence texts of
	// the bundled libraries. Shipped in the root jar and in the engine jar (the one that holds BlueMap and its libraries).
	if (path == ":" || path == ":engine") {
		tasks.named<Jar>("jar") {
			from(rootProject.file("licenses/LICENSE_BlueMap"))
			from(rootProject.file("THIRD_PARTY_NOTICES"))
			from(rootProject.file("licenses")) {
				exclude("LICENSE_BlueMap")
				into("licenses")
			}
		}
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

// Two jars to install. The root jar is the server mod (bluemap-bta-server-<version>.jar): it nests the server-side
// modules. The exporter module is its own small client mod (bluemap-bta-exporter-<version>.jar, built next to the root
// jar): players put it in their client to export the resource pack, admins copy the pack to the server.
extensions.configure<BasePluginExtension> { archivesName = "bluemap-bta-server" }
val exporterModule = ":exporter"
dependencies {
	subprojects.filter { it.path != exporterModule }.forEach { "include"(project(it.path)) }
}

project(exporterModule) {
	extensions.configure<BasePluginExtension> { archivesName = "bluemap-bta-exporter" }
	tasks.named<Jar>("jar") { destinationDirectory = rootProject.layout.buildDirectory.dir("libs") }
}
tasks.named("build") { dependsOn("$exporterModule:build") }
