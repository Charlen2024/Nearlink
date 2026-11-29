import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.charlen2024.nearlink"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.charlen2024.nearlink"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.environmentVariable("NEARLINK_VERSION_CODE").orNull?.toIntOrNull() ?: 1
        versionName = providers.environmentVariable("NEARLINK_VERSION").orNull ?: "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

    signingConfigs {
        create("release") {
            val keystorePath = providers.environmentVariable("NEARLINK_KEYSTORE_PATH").orNull
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("NEARLINK_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("NEARLINK_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("NEARLINK_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (!providers.environmentVariable("NEARLINK_KEYSTORE_PATH").orNull.isNullOrBlank())
                signingConfig = signingConfigs.getByName("release")
        }
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("nearlink.repositoryRoot", rootProject.projectDir.parentFile.absolutePath)
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20250517")
}
