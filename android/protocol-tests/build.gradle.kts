plugins {
    kotlin("jvm") version "2.0.21"
}

repositories {
    mavenCentral()
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets {
        main {
            // Compile production adapters directly so these tests cannot drift to a copied implementation.
            kotlin.srcDir("../app/src/main/java")
            kotlin.include("com/yoruprism/app/net/ApiProtocol.kt", "com/yoruprism/app/net/LlmUsage.kt")
        }
        test {
            kotlin.srcDir("../app/src/test/java")
            // JVM-only boundaries replace Android storage, UI logging, and unrelated domain services.
            kotlin.srcDir("src/fixtures/kotlin")
            kotlin.srcDir("../app/src/main/java")
            kotlin.include(
                "**/PlainLlm.kt", "**/AuxModelConfig.kt", "**/YoruPrismParams.kt",
                "**/F3.kt", "**/F3Prefs.kt", "**/ProactiveGate.kt",
                "**/*Test.kt", "**/*Fixture.kt"
            )
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.6.4")
    testImplementation("junit:junit:4.13.2")
}
