import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.shadow)
}

kotlin { jvmToolchain(17) }

compose.resources {
    packageOfResClass = "dev.corral.ui.resources"
}

// Packaging is per OS: one build leg carries exactly one Skiko runtime native, except the
// transition-only `bridge` leg, which carries BOTH linux-x64 and windows-x64 so one flat
// legacy-named corral-<version>.zip can update pre-per-OS appliers. The property is opt-in
// (`-Pcorral.targetOs=linux|windows|bridge`); with no property the build keeps the host's own
// Compose runtime, so plain `./gradlew shadowJar` / make-installer.sh / install.sh need no flag.
val corralTargetOs: Provider<String> = providers.gradleProperty("corral.targetOs")
    .map { it.trim().lowercase() }
val explicitTargetOs: String? = corralTargetOs.orNull
val supportedTargetOs = listOf("linux", "windows", "bridge")
if (explicitTargetOs != null && explicitTargetOs !in supportedTargetOs) {
    throw GradleException(
        "unsupported corral.targetOs '$explicitTargetOs'; supported values: ${supportedTargetOs.joinToString(", ")}",
    )
}

fun hostOsName(): String {
    val name = System.getProperty("os.name").lowercase()
    return when {
        name.contains("win") -> "windows"
        name.contains("linux") -> "linux"
        name.contains("mac") -> "macos"
        else -> name
    }
}

val selectedTargetOs: String = explicitTargetOs ?: hostOsName()

dependencies {
    implementation(project(":corral-common"))
    implementation(project(":corral-update"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.contentnegotiation)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.compose.desktop)
    implementation(compose.components.resources)
    implementation(libs.koin.core)
    if (explicitTargetOs == null) {
        // Host default: the same runtime plain local builds always used, with no flag required.
        runtimeOnly(compose.desktop.currentOs)
    } else {
        // Explicit leg: select the Skiko runtime(s) directly instead of compose.desktop.currentOs,
        // which resolves from the BUILD host (a Windows leg built on Linux would otherwise pull
        // Linux natives). Each artifact brings the named OS's Skiko native.
        when (explicitTargetOs) {
            "linux" -> runtimeOnly(libs.skiko.awt.runtime.linux.x64)
            "windows" -> runtimeOnly(libs.skiko.awt.runtime.windows.x64)
            // Transition-only bridge leg: both desktop OS natives in one jar so the legacy flat
            // corral-<version>.zip updates old Linux appliers and serves Windows too.
            "bridge" -> {
                runtimeOnly(libs.skiko.awt.runtime.linux.x64)
                runtimeOnly(libs.skiko.awt.runtime.windows.x64)
            }
        }
    }
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.testhost)
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.ktor.server.contentnegotiation)
    testImplementation(libs.ktor.server.websockets)
}

tasks.shadowJar {
    archiveBaseName.set("corral-ui")
    // Keep the stable `corral-ui-all.jar` name the launcher/installer reference; the version
    // rides in the manifest and the corral-version resource instead.
    archiveVersion.set("")
    manifest {
        attributes["Main-Class"] = "dev.corral.ui.CorralUiKt"
        attributes["Implementation-Version"] = project.version
    }
}

// The console carries its OWN version: the two jars are installed and updated separately and can
// disagree, so the UI must be able to report the version baked into the UI jar.
tasks.processResources {
    val corralVersion = project.version.toString()
    inputs.property("corralVersion", corralVersion)
    val resourcesDir = destinationDir
    doLast { resourcesDir.resolve("corral-version").writeText(corralVersion) }
}

// The packaging gate: the shadow jar must carry exactly the selected leg's Skiko native(s) and no
// foreign OS native. A stray compose.desktop.currentOs on a Linux runner would drag linux .so
// entries into the Windows jar, and the row-44 failure is a console that cannot boot for a missing
// native. The transition-only `bridge` leg deliberately carries both linux-x64 and windows-x64
// (no macOS). Checks the zip entries directly, independent of the Gradle dependency graph.
tasks.register("verifyOsNatives") {
    group = "verification"
    description = "Assert the built corral-ui-all.jar carries only the selected OS leg's Skiko native(s)."
    dependsOn(tasks.shadowJar)
    val jar = tasks.shadowJar.flatMap { it.archiveFile }
    val targetOs = selectedTargetOs
    doLast {
        val archive = jar.get().asFile
        if (!archive.isFile) {
            throw GradleException("verifyOsNatives: UI jar not built at $archive")
        }
        val expected = when (targetOs) {
            "linux" -> listOf("libskiko-linux-x64.so")
            "windows" -> listOf("skiko-windows-x64.dll")
            "bridge" -> listOf("libskiko-linux-x64.so", "skiko-windows-x64.dll")
            else -> throw GradleException(
                "verifyOsNatives: unsupported OS '$targetOs'; supported values: ${supportedTargetOs.joinToString(", ")}",
            )
        }
        val nativeSuffixes = listOf(".so", ".dll", ".dylib")
        val natives = ZipFile(archive).use { zip ->
            zip.entries().asSequence()
                .map { it.name.substringAfterLast('/') }
                .filter { name -> nativeSuffixes.any { name.endsWith(it) } }
                .sorted()
                .toList()
        }
        if (natives != expected) {
            val foreign = natives.filterNot { it in expected }
            val missing = expected.filterNot { it in natives }
            throw GradleException(
                "verifyOsNatives: corral-ui-all.jar for '$targetOs' has native entries $natives " +
                    "(expected $expected; foreign=$foreign, missing=$missing)",
            )
        }
        logger.lifecycle("verifyOsNatives: $targetOs leg carries exactly $expected")
    }
}
