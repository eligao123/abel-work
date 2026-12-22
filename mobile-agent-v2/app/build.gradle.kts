plugins {
    id("com.android.application")
    kotlin("android")
}

val marsVersionCode = providers.environmentVariable("MARS_VERSION_CODE")
    .map(String::toInt)
    .orElse(1)
val marsVersionName = providers.environmentVariable("MARS_VERSION_NAME")
    .orElse("0.1.0-M1")
val marsKeystorePath = providers.environmentVariable("MARS_KEYSTORE_PATH")
val marsKeystorePassword = providers.environmentVariable("MARS_KEYSTORE_PASSWORD")
val marsKeyAlias = providers.environmentVariable("MARS_KEY_ALIAS")
val marsKeyPassword = providers.environmentVariable("MARS_KEY_PASSWORD")

if (
    providers.environmentVariable("CI").orNull == "true" &&
    gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) } &&
    marsKeystorePath.orNull.isNullOrBlank()
) {
    error("CI release builds require MARS_KEYSTORE_PATH")
}

android {
    namespace = "org.mobileagent.v2.app"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    signingConfigs {
        create("marsRelease") {
            storeFile = marsKeystorePath.orNull?.let(::file)
            storePassword = marsKeystorePassword.orNull
            keyAlias = marsKeyAlias.orNull
            keyPassword = marsKeyPassword.orNull
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    defaultConfig {
        applicationId = "org.mobileagent.v2.app"
        minSdk = 31
        targetSdk = 35
        versionCode = marsVersionCode.get()
        versionName = marsVersionName.get()
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        getByName("release") {
            if (!marsKeystorePath.orNull.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("marsRelease")
            }
        }
    }

    flavorDimensions += "mode"
    productFlavors {
        create("standard") {
            dimension = "mode"
            applicationId = "org.mobileagent.v2.app"
            minSdk = 31
            targetSdk = 35
            buildConfigField("boolean", "WORKSTATION_MODE", "false")
        }
        create("workstation") {
            dimension = "mode"
            applicationId = "com.termux"
            minSdk = 28
            targetSdk = 28
            buildConfigField("boolean", "WORKSTATION_MODE", "true")
        }
    }

    sourceSets {
        getByName("main") {
            java.srcDir("../native-rust/generated/kotlin")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }
}

androidComponents {
    onVariants(selector().withFlavor("mode" to "standard").withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(providers.environmentVariable("MARS_VERSION_CODE").map(String::toInt).orElse(8))
            output.versionName.set(providers.environmentVariable("MARS_VERSION_NAME").orElse("0.1.0-M8"))
        }
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.activity:activity:1.9.3")
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation(project(":core-spi"))
    implementation(project(":core-kernel"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.47.2.0")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
