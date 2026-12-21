import dev.detekt.gradle.Detekt
import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    id("com.android.application") version "9.4.1" apply false
    id("com.android.library") version "9.4.1" apply false
    // AGP 9's built-in Kotlin is 2.2.10; the Compose compiler plugin must match it.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    id("dev.detekt") version "2.0.0-alpha.6" apply false
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
}

subprojects {
    plugins.withId("com.android.base") {
        apply(plugin = "org.jlleitschuh.gradle.ktlint")
        apply(plugin = "dev.detekt")
        dependencies.add("detektPlugins", "io.nlopez.compose.rules:detekt:0.6.8")
        configure<KtlintExtension> {
            android.set(true)
            verbose.set(true)
            outputToConsole.set(true)
            filter {
                exclude("**/build/**")
                exclude("**/generated/**")
            }
        }
        tasks.withType<Detekt>().configureEach {
            buildUponDefaultConfig = true
            config.setFrom(rootProject.file("detekt.yml"))
            exclude("**/build/**", "**/generated/**")
        }
    }
    plugins.withId("com.android.application") {
        extensions.configure<com.android.build.api.dsl.ApplicationExtension> {
            lint {
                lintConfig = rootProject.file("lint.xml")
                warningsAsErrors = true
                abortOnError = true
            }
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            lint {
                lintConfig = rootProject.file("lint.xml")
                warningsAsErrors = true
                abortOnError = true
            }
        }
    }
}
