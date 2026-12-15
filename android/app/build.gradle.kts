import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.lhrb.app.glowkin"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.lhrb.app.glowkin"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        // If AGP reads this during configuration, Gradle tracks the stamp as a cache input.
        val suffix = providers.of(DebugVersionSuffix::class.java) {
            parameters.workingDirectory.set(layout.projectDirectory)
        }
        variant.outputs.forEach { output ->
            val baseVersion = output.versionName.get()
            output.versionName.set(suffix.map { baseVersion + it })
        }
    }
}

abstract class DebugVersionSuffix : ValueSource<String, DebugVersionSuffix.Parameters> {
    interface Parameters : ValueSourceParameters {
        val workingDirectory: DirectoryProperty
    }

    override fun obtain(): String {
        val sha = try {
            val git = ProcessBuilder("git", "rev-parse", "--short=8", "HEAD")
                .directory(parameters.workingDirectory.get().asFile)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val output = git.inputStream.bufferedReader().use { it.readText().trim() }
            if (git.waitFor() == 0 && output.isNotEmpty()) output.take(4) else "unknown"
        } catch (_: IOException) {
            "unknown"
        }
        val timestamp = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss", Locale.ROOT)
            .withZone(ZoneOffset.UTC)
            .format(Instant.now())
        return "-debug $sha $timestamp"
    }
}

dependencies {
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.commonmark.core)
    implementation(libs.commonmark.gfm.tables)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
