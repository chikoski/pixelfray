import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("androidx.baselineprofile")
    id("info.chikoski.r8-baseline-profile")
    id("io.github.wasm2kt")
}

abstract class DownloadMediaPipeModelTask : DefaultTask() {
    @get:Input
    abstract val fileName: Property<String>

    @get:Input
    abstract val modelUrl: Property<String>

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun download() {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        val targetName = fileName.get()
        val outFile = dir.resolve(targetName)
        val expected = expectedSha256.get().lowercase()
        if (outFile.isFile && sha256Hex(outFile.readBytes()) == expected) {
            return
        }
        val tmpFile = dir.resolve("$targetName.tmp")
        var connection: HttpURLConnection? = null
        try {
            val opened = URI(modelUrl.get()).toURL().openConnection().apply {
                connectTimeout = 30_000
                readTimeout = 30_000
            }
            connection = opened as? HttpURLConnection
            opened.getInputStream().use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            val actual = sha256Hex(tmpFile.readBytes())
            if (actual != expected) {
                error("SHA-256 mismatch for $targetName: expected $expected, got $actual")
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            connection?.disconnect()
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

val downloadSelfieSegmenterModel = tasks.register<DownloadMediaPipeModelTask>("downloadSelfieSegmenterModel") {
    fileName.set("selfie_segmenter.tflite")
    modelUrl.set("https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/1/selfie_segmenter.tflite")
    expectedSha256.set("191ac9529ae506ee0beefa6b2c945a172dab9d07d1e802a290a4e4038226658b")
    outputDir.set(layout.buildDirectory.dir("generated/mediapipeAssets/selfie"))
}

val downloadInteractiveSegmenterModel = tasks.register<DownloadMediaPipeModelTask>("downloadInteractiveSegmenterModel") {
    fileName.set("magic_touch.tflite")
    modelUrl.set("https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite")
    expectedSha256.set("e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25")
    outputDir.set(layout.buildDirectory.dir("generated/mediapipeAssets/interactive"))
}

android {
    namespace = "info.chikoski.pixelfray"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "info.chikoski.pixelfray"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        noCompress += "tflite"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

wasm2kt {
    components {
        register("pngGlitch") {
            source.set(file("src/main/wasm/png-glitch-component.wasm"))
            packageName.set("info.chikoski.pixelfray.pngglitch")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.window:window:1.3.0")

    val cameraVersion = "1.7.0"
    implementation("androidx.camera:camera-core:$cameraVersion")
    implementation("androidx.camera:camera-camera2:$cameraVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraVersion")
    implementation("com.google.mediapipe:tasks-vision:1.2.3")

    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    "baselineProfile"(project(":baselineprofile"))

    implementation("androidx.appfunctions:appfunctions:1.0.0")
    ksp("androidx.appfunctions:appfunctions-compiler:1.0.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            downloadSelfieSegmenterModel,
            DownloadMediaPipeModelTask::outputDir,
        )
        variant.sources.assets?.addGeneratedSourceDirectory(
            downloadInteractiveSegmenterModel,
            DownloadMediaPipeModelTask::outputDir,
        )
    }
}

r8BaselineProfile {
    includePackages.addAll(
        "info.chikoski.pixelfray",
        "wasm2kt.runtime",
    )
    includeClasses.add("com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph")
    startupClasses.addAll(
        "info.chikoski.pixelfray.MainActivity",
        "info.chikoski.pixelfray.GlitchCameraScreenKt",
        "info.chikoski.pixelfray.ComposableSingletons\$GlitchCameraScreenKt",
        "info.chikoski.pixelfray.GlitchViewModel",
        "info.chikoski.pixelfray.GlitchEngine",
        "info.chikoski.pixelfray.PreviewRenderer",
        "info.chikoski.pixelfray.RecipePresets",
        "info.chikoski.pixelfray.AdaptiveLayoutModeKt",
    )
}

baselineProfile {
    // Release profiles are derived directly from R8 outputs by info.chikoski.r8-baseline-profile.
    // Keep :baselineprofile wired for FramePipelineBenchmark and manual profile collection only.
    automaticGenerationDuringBuild = false
    dexLayoutOptimization = false
}
