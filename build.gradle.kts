import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // The oldest supported IDE (2025.3) ships Kotlin 2.2.
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
        // Without this, our classes get copies of the IDE's own default methods, some of them deprecated.
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        pluginVerifier()
        zipSigner()
        // Build against the oldest supported version.
        intellijIdea("2025.3")
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "253"
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            // Each IDE takes several GB, so one can be checked at a time: -PverifyIde=2026.1, or a path to an installed IDE.
            val chosen = providers.gradleProperty("verifyIde").orNull
            for (ide in chosen?.let(::listOf) ?: listOf("2025.3", "2026.1", "2026.2", "2026.3")) {
                if (ide.startsWith("/")) local(ide) else create(IntelliJPlatformType.IntellijIdea, ide)
            }
        }
    }

    // Keys and the publishing token come only from the environment, never from a file here.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}

// Tests that need no IDE run on their own, side by side with the ones that do.
val plainTests = listOf("io.codzee.review.api.*", "io.codzee.review.auth.*", "io.codzee.review.git.*", "io.codzee.review.review.*")

tasks {
    processResources {
        val version = project.version.toString()
        inputs.property("version", version)
        filesMatching("codzee-version.txt") { expand("version" to version) }
    }

    test {
        filter { plainTests.forEach(::excludeTestsMatching) }
    }

    val plainTest = register<Test>("plainTest") {
        description = "Tests that need no IDE"
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        // The compile classpath adds the libraries that normally come from the IDE.
        classpath = sourceSets.test.get().runtimeClasspath + sourceSets.test.get().compileClasspath
        filter { plainTests.forEach(::includeTestsMatching) }
        maxParallelForks = 3
    }

    check { dependsOn(plainTest) }

    // Development: ./gradlew fakeCodzee, then ./gradlew runIde -PcodzeeApi=http://localhost:4000
    runIde {
        providers.gradleProperty("codzeeApi").orNull?.let { systemProperty("codzee.api.url", it) }
    }

    register<JavaExec>("fakeCodzee") {
        description = "A pretend Codzee on this computer, for trying the plugin without an account"
        // The compile classpath adds the Kotlin library, which normally comes from the IDE.
        classpath = sourceSets.test.get().runtimeClasspath + sourceSets.test.get().compileClasspath
        mainClass = "io.codzee.review.FakeCodzeeKt"
    }
}
