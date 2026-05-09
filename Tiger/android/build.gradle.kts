// Tiger Device Spoofer - Root build.gradle.kts
// Shared configuration for all Android modules

allprojects {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://api.xposed.info/") }
    }
}

rootProject.layout.buildDirectory.set(file("../build"))

subprojects {
    project.layout.buildDirectory.set(
        rootProject.layout.buildDirectory.dir(project.name)
    )
}

subprojects {
    project.evaluationDependsOn(":app")
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

// Shared version constants accessible via rootProject.extra
extra.apply {
    // Kotlin & Coroutines
    set("kotlinVersion", "2.0.21")
    set("coroutinesVersion", "1.9.0")
    set("serializationVersion", "1.7.3")

    // Android SDK
    set("compileSdkVersion", 36)
    set("minSdkVersion", 29)
    set("targetSdkVersion", 36)

    // AndroidX
    set("roomVersion", "2.6.1")
    set("lifecycleVersion", "2.8.7")
    set("coreKtxVersion", "1.15.0")

    // Protobuf
    set("protobufVersion", "4.28.2")

    // LSPosed / Xposed
    set("xposedApiVersion", "82")
}
