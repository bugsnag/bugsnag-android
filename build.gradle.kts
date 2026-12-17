import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compatibility) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.ktlint) apply false
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }

    gradle.projectsEvaluated {
        tasks.withType<JavaCompile> {
            options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
        }
    }
}

subprojects {
    tasks.withType(KotlinCompile::class.java).configureEach {
        compilerOptions {
            allWarningsAsErrors.set(true)
            apiVersion.set(KotlinVersion.fromVersion(libs.versions.kotlin.lang.get()))
            languageVersion.set(KotlinVersion.fromVersion(libs.versions.kotlin.lang.get()))
            jvmTarget.set(JvmTarget.fromTarget(Versions.java.toString()))
            freeCompilerArgs.addAll(
                "-Xno-call-assertions",
                "-Xno-receiver-assertions",
                "-Xno-param-assertions",
                // the SDK deliberately targets Kotlin 1.9 consumers; the 2.x compiler warns that
                // language/api version 1.9 is deprecated, which allWarningsAsErrors would fail on
                "-Xsuppress-version-warnings"
            )
        }
    }
}
