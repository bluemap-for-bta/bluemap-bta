// The server host: runs the BlueMap engine inside a BTA dedicated server.
// Its classes are compiled against the fork's unrelocated packages and then relocated the same way
// as the engine (blueMapRelocations in the root build), without bundling anything.

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
	alias(libs.plugins.shadow)
}

dependencies {
	// Provided at runtime by the engine module (relocated).
	"compileOnly"(libs.bluemapCommon)
	"compileOnly"(libs.bluecommandsBrigadier)
	"compileOnly"(project(":registry-export"))
}

@Suppress("UNCHECKED_CAST")
val applyBlueMapRelocations = rootProject.extra["applyBlueMapRelocations"] as (ShadowJar) -> Unit

val shadowJar = tasks.named<ShadowJar>("shadowJar") {
	configurations = emptyList()
	archiveClassifier = "shadow"
	applyBlueMapRelocations(this)
}

val classesDirs = the<SourceSetContainer>()["main"].output.classesDirs

tasks.named<Jar>("jar") {
	dependsOn(shadowJar)
	// Replace the module's own (unrelocated) classes with their relocated versions.
	exclude { element -> classesDirs.any { element.file.startsWith(it) } }
	from(shadowJar.flatMap { it.archiveFile }.map { zipTree(it) }) {
		include("**/*.class")
	}
}
