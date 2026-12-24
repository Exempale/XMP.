import com.google.protobuf.gradle.proto

plugins {
    id("com.android.library")
    id("com.google.protobuf") version "0.10.1"
}

android {
    namespace = "xyz.gianlu.librespot"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:3.25.8" }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins { create("java") { option("lite") } }
        }
    }
}

dependencies {
    api("com.google.protobuf:protobuf-javalite:3.25.8")
    api("org.slf4j:slf4j-api:2.0.13")
    api("com.gitlab.mvysny.slf4j:slf4j-handroid:2.0.13")
    api("org.jetbrains:annotations:23.0.0")
    api("com.google.code.gson:gson:2.11.0")
    api("org.jcraft:jorbis:0.0.17")
    api("com.badlogicgames.jlayer:jlayer:1.0.2-gdx")
    api(libs.http)
    testImplementation("junit:junit:4.13.2")
}
