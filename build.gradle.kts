// Adapted from the IntelliJ Platform Plugin Template; see NOTICE.
import org.jetbrains.changelog.Changelog
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.DataGrip
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.GoLand
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.IntellijIdeaUltimate
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.Rider
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.models.ProductRelease.Channel
import org.jetbrains.intellij.platform.gradle.tasks.PublishPluginTask

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog")
}

val liveDriver = configurations.create("liveDriver") { isTransitive = false }
val recordingRuntime = configurations.create("recordingRuntime") { isTransitive = false }

dependencies {
    liveDriver("com.microsoft.sqlserver:mssql-jdbc:13.6.3.jre11")
    recordingRuntime(kotlin("stdlib"))
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("junit:junit:4.13.2")

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        intellijIdea("2026.2.5")
        bundledPlugins("com.intellij.database")
        testFramework(TestFrameworkType.Platform)
    }
}

// Database Tools loads JDBC drivers in another JVM, outside the test classpath.
val recordingDriver = tasks.register<Jar>("recordingDriver") {
    archiveClassifier = "recording-driver"
    from(sourceSets.test.get().output) { include("com/homeruntech/boundary/testing/**") }
    from(zipTree(recordingRuntime.singleFile))
}

tasks.test {
    dependsOn(recordingDriver)
    systemProperty("boundary.recording.jar", recordingDriver.get().archiveFile.get().asFile.absolutePath)
    val target = providers.systemProperty("boundary.live.target").orNull
    if (target.isNullOrBlank()) {
        exclude("**/LiveStageTest.class")
    } else {
        systemProperty("boundary.live.target", target)
        systemProperty("boundary.live.jar", liveDriver.singleFile.absolutePath)
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Live controller") { true }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors = true
    }
}

intellijPlatform {
    // The scaffold uses no forms or instrumentation and must build on a standard JDK.
    instrumentCode = false

    pluginConfiguration {
        ideaVersion {
            sinceBuild = "262"
        }
        // Marketplace "What's New": this version's CHANGELOG.md section, or Unreleased before the release commit.
        val changelog = project.changelog
        changeNotes = providers.gradleProperty("version").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased()).withHeader(false).withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }
    }

    signing {
        certificateChain.set(providers.environmentVariable("CERTIFICATE_CHAIN"))
        privateKey.set(providers.environmentVariable("PRIVATE_KEY"))
        password.set(providers.environmentVariable("PRIVATE_KEY_PASSWORD"))
    }

    publishing {
        token.set(providers.environmentVariable("PUBLISH_TOKEN"))
        // This flag controls the update only. The Marketplace listing stays Hidden.
        hidden.set(false)
    }

    pluginVerification {
        ides {
            // CI verifies one IDE family per job on Linux (-PverifierIde=IU|RD|DB|GO, see .github/workflows/build.yml):
            // verification is bytecode analysis, so one OS suffices, and one family per job keeps each runner's disk
            // within limits. Without the property, all families are verified.
            val installerFamilies = mapOf("IU" to IntellijIdeaUltimate, "DB" to DataGrip, "GO" to GoLand)
            val family = providers.gradleProperty("verifierIde").orNull
            val installerTypes = if (family == null) installerFamilies.values.toList() else listOfNotNull(installerFamilies[family])

            if (installerTypes.isNotEmpty()) {
                select {
                    types = installerTypes
                    channels = listOf(Channel.RELEASE)
                    sinceBuild = "262"
                }
                latest {
                    types = installerTypes
                    channels = listOf(Channel.EAP)
                    sinceBuild = "262"
                }
            }
            // Rider cannot be verified from its installer, and the release selection only produces installer
            // dependencies, so Rider versions are listed explicitly (verifierRiderVersions in gradle.properties).
            if (family == null || family == "RD") {
                providers.gradleProperty("verifierRiderVersions").get().split(',').map(String::trim).forEach { version ->
                    create(Rider, version) { useInstaller = false }
                }
            }
        }
    }
}

providers.gradleProperty("reviewedPluginZip").orNull?.let { archivePath ->
    tasks.named<PublishPluginTask>("publishPlugin") {
        // Replace both the archive input and the build/sign task dependencies.
        archiveFiles.setFrom(layout.projectDirectory.file(archivePath))
        setDependsOn(emptyList<Any>())
    }
}

tasks.processResources {
    from(listOf("LICENSE", "NOTICE")) {
        into("META-INF")
    }
    from("licenses/intellij-platform-plugin-template.LICENSE") {
        into("META-INF/licenses")
    }
}

// Manual checks in an installed IDE (for example Rider): LOCAL_IDE_PATH=<IDE install folder> ./gradlew runLocalIde
providers.environmentVariable("LOCAL_IDE_PATH").orNull?.let { idePath ->
    intellijPlatformTesting.runIde.register("runLocalIde") {
        localPath = file(idePath)
    }
}
