import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    `java-gradle-plugin`
}

group = "info.chikoski.r8baselineprofile"
version = "0.1.0"

dependencies {
    compileOnly("com.android.tools.build:gradle-api:9.5.1")
    compileOnly("com.android.tools.build:gradle:9.5.1")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(gradleTestKit())
    testImplementation("com.android.tools.build:gradle-api:9.5.1")
    testImplementation("com.android.tools.build:gradle:9.5.1")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

gradlePlugin {
    plugins {
        create("r8BaselineProfile") {
            id = "info.chikoski.r8-baseline-profile"
            implementationClass = "info.chikoski.r8baselineprofile.R8BaselineProfilePlugin"
            displayName = "R8 Baseline Profile Plugin"
            description = "Generates ART baseline profiles from R8 mapping and DEX outputs without an emulator."
        }
    }
}
