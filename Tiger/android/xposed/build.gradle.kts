plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.tiger.xposed"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // LSPosed / Xposed API (compileOnly - provided at runtime by framework)
    compileOnly("de.robv.android.xposed:api:82")

    // Kotlin stdlib
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")

    // Kotlin Coroutines (for async config fetching)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Kotlin Serialization (for config deserialization)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Protobuf lite (for IPC with tigerd)
    implementation("com.google.protobuf:protobuf-kotlin-lite:4.28.2")

    // Shared data models from tigerd module
    implementation(project(":tigerd"))

    // ========================================================================
    // Test Dependencies
    // ========================================================================

    // JUnit 5
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.10.2")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.2")

    // Kotest Property-Based Testing
    testImplementation("io.kotest:kotest-property:5.8.0")
    testImplementation("io.kotest:kotest-assertions-core:5.8.0")
    testImplementation("io.kotest:kotest-runner-junit5:5.8.0")

    // MockK for mocking Xposed framework and Android APIs
    testImplementation("io.mockk:mockk:1.13.9")

    // Kotlin test
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.21")

    // Xposed API for test compilation
    testImplementation("de.robv.android.xposed:api:82")
}
