// The exporter: a client-only mod, shipped as its own jar (see the root build), that exports the resource pack.

// Development-only runtime for `./gradlew :exporter:runClient` (same as the BTA example mod template); none of this
// ends up in the mod jar. Natives are picked for the machine running the build.
val lwjglNatives = System.getProperty("os.name").let { name ->
	val arch = System.getProperty("os.arch")
	when {
		name.startsWith("Windows") -> if (arch.startsWith("aarch64")) "natives-windows-arm64" else "natives-windows"
		name.startsWith("Mac") -> if (arch.startsWith("aarch64")) "natives-macos-arm64" else "natives-macos"
		else -> if (arch.startsWith("aarch64")) "natives-linux-arm64" else "natives-linux"
	}
}

dependencies {
	"runtimeClasspath"(rootProject.libs.clientJar)
	val lwjgl = rootProject.libs.versions.lwjgl.get()
	"localRuntime"(platform("org.lwjgl:lwjgl-bom:$lwjgl"))
	listOf("lwjgl", "lwjgl-glfw", "lwjgl-openal", "lwjgl-opengl", "lwjgl-stb").forEach {
		"localRuntime"("org.lwjgl:$it::$lwjglNatives")
	}
}
