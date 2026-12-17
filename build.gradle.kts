import groovy.json.JsonSlurper
import org.jetbrains.changelog.Changelog
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.gradle.jvm.tasks.Jar
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog")
}

val smokeSources = layout.projectDirectory.dir("examples/smoke")
val smokeManifest = JsonSlurper().parseText(providers.fileContents(smokeSources.file("package.json")).asText.get()) as Map<*, *>
val smokeHonoVersion = (smokeManifest["dependencies"] as Map<*, *>)["hono"] as String
val smokeHono = configurations.create("smokeHono") {
    isCanBeConsumed = false
    isTransitive = false
}

group = "io.github.darleywey"
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
    }
}

dependencies {
    intellijPlatform {
        val localIdePath = providers.gradleProperty("localIdePath")
        if (localIdePath.isPresent) {
            local(localIdePath.get())
        } else {
            webstorm(providers.gradleProperty("platformVersion").getOrElse("2026.2.0.1"))
        }
        bundledPlugin("JavaScript")
        testBundledPlugin("com.intellij.zh")
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
    // The Maven Central sources archive contains the original npm distribution, including its TS declarations.
    add(smokeHono.name, "org.mvnpm:hono:$smokeHonoVersion:sources@jar")
}

val smokeProject = layout.buildDirectory.dir("test-projects/smoke")
val prepareSmokeExample = tasks.register<Sync>("prepareSmokeExample") {
    into(smokeProject)
    from(smokeSources) {
        include(
            "app.ts",
            "app.cjs",
            "routes/**",
            "clients/**",
            "types/**",
            "cases/**",
            "runtime.test.mjs",
            "package.json",
            "expected-routes.json",
            "requests.http",
        )
    }
    from(zipTree(smokeHono.elements.map { it.single().asFile })) {
        include("package/**")
        eachFile { path = "node_modules/hono/" + path.removePrefix("package/") }
        includeEmptyDirs = false
    }
}

changelog {
    groups.empty()
    repositoryUrl = "https://github.com/Darley-Wey/hono-endpoints"
}

intellijPlatform {
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginConfiguration {
        id = "io.github.darleywey.hono-endpoints"
        name = "Hono Endpoints"
        version = providers.gradleProperty("pluginVersion")

        description = """
            Native Hono support for the JetBrains Endpoints tool window.
            Discover Hono HTTP routes, navigate between server declarations and client code
            (URL literals, app.request(), and Hono RPC clients such as hc and testClient),
            find route usages, generate HTTP Client requests, and provide OpenAPI,
            native JavaScript/TypeScript documentation, and client examples.
        """.trimIndent()

        val changelog = project.changelog
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null }
        }

        vendor {
            name = "Darley-Wey"
            url = "https://github.com/Darley-Wey"
        }
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.WebStorm, "2026.2.2")
        }
        // Marketplace rejects internal API usage; enforce the same boundary in CI.
        failureLevel.set(listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_WARNINGS,
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
            VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
            VerifyPluginTask.FailureLevel.NON_EXTENDABLE_API_USAGES,
            VerifyPluginTask.FailureLevel.PLUGIN_STRUCTURE_WARNINGS,
            VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
            VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
        ))
    }
}

tasks {
    withType<Jar>().configureEach {
        manifest.attributes["Implementation-Version"] = project.version.toString()
    }

    publishPlugin {
        providers.gradleProperty("releaseArchive").orNull?.let {
            archiveFile.set(layout.projectDirectory.file(it))
        }
    }

    test {
        useJUnit()
        dependsOn(prepareSmokeExample)
        inputs.dir(smokeProject).withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("hono.smoke.project", smokeProject.get().asFile.absolutePath)
    }
}
