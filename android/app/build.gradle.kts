import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun loadReleaseSigningProps(): Properties {
    val props = Properties()
    val envFile = System.getenv("PASEOLLY_KEYSTORE_FILE")
    if (!envFile.isNullOrBlank()) {
        props["storeFile"] = envFile
        props["storePassword"] = System.getenv("PASEOLLY_KEYSTORE_PASSWORD") ?: ""
        props["keyAlias"] = System.getenv("PASEOLLY_KEY_ALIAS") ?: "paseolly"
        props["keyPassword"] = System.getenv("PASEOLLY_KEY_PASSWORD") ?: ""
        return props
    }
    val localSigning = File(System.getProperty("user.home"), ".config/paseolly/signing.properties")
    if (localSigning.exists()) {
        localSigning.inputStream().use { props.load(it) }
    }
    return props
}

val releaseSigningProps = loadReleaseSigningProps()

android {
    namespace = "com.paseolly.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.paseolly.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = releaseSigningProps.getProperty("storeFile").orEmpty()
            if (ksPath.isNotBlank() && File(ksPath).exists()) {
                storeFile = File(ksPath)
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                keyPassword = releaseSigningProps.getProperty("keyPassword")
            }
        }
    }

    androidResources {
        // Keep runtime.tgz stored as-is so AAPT2 never re-compresses or strips extensions.
        noCompress += listOf("tgz")
    }

    packaging {
        jniLibs {
            // Required so nativeLibraryDir contains executable ARM64 binaries under targetSdk 35 W^X.
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val relCfg = signingConfigs.getByName("release")
            if (relCfg.storeFile?.exists() == true) {
                signingConfig = relCfg
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
