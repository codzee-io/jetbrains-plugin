import org.jetbrains.intellij.platform.gradle.TestFrameworkType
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
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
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
}

// Tests that need no IDE run on their own, side by side with the ones that do.
val plainTests = listOf("io.codzee.review.api.*", "io.codzee.review.auth.*", "io.codzee.review.git.*", "io.codzee.review.review.*")

tasks {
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
