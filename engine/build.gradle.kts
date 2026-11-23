// The BlueMap engine (the fork's core and common projects) packaged as a Fabric library mod.
// Everything is shaded and relocated (see blueMapRelocations in the root build), except what
// BlueMapAPI exposes to other mods: the API itself, flow-math (nested as its own jar) and Gson
// (BTA's own copy).

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
	alias(libs.plugins.shadow)
}

val shadowInclude: Configuration = configurations.create("shadowInclude")
configurations.named("implementation") { extendsFrom(shadowInclude) }

dependencies {
	"shadowInclude"(libs.bluemapCommon) {
		exclude(group = "com.google.code.gson", module = "gson")
		exclude(group = "com.flowpowered", module = "flow-math")
	}
	// BTA ships Brigadier itself; only the bridge is bundled
	"shadowInclude"(libs.bluecommandsBrigadier) {
		exclude(group = "com.mojang", module = "brigadier")
	}
	"implementation"(libs.flowMath)
	"include"(libs.flowMath)
}

@Suppress("UNCHECKED_CAST")
val applyBlueMapRelocations = rootProject.extra["applyBlueMapRelocations"] as (ShadowJar) -> Unit

val shadowJar = tasks.named<ShadowJar>("shadowJar") {
	configurations = listOf(shadowInclude)
	archiveClassifier = "shadow"
	applyBlueMapRelocations(this)

	// Not relocated correctly and not needed (same as upstream's Fabric build).
	exclude("META-INF/services/net.kyori.adventure*")
	exclude("META-INF/services/org.spongepowered.configurate*")
	exclude("module-info.class", "META-INF/versions/*/module-info.class")
}

// Without remapping (BTA is not obfuscated), the plain jar is the mod jar: Loom nests the include
// jars into it and adds them to fabric.mod.json. Add the shaded classes on top.
tasks.named<Jar>("jar") {
	dependsOn(shadowJar)
	from(shadowJar.flatMap { it.archiveFile }.map { zipTree(it) }) {
		exclude("fabric.mod.json", "META-INF/MANIFEST.MF")
	}
	duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
