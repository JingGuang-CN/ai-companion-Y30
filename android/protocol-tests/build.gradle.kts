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
            kotlin.include("com/y30/app/net/ApiProtocol.kt", "com/y30/app/net/LlmUsage.kt")
        }
        test {
            kotlin.srcDir("../app/src/test/java")
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation("junit:junit:4.13.2")
}
