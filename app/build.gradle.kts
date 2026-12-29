plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val hasFirebase=file("google-services.json").isFile
if(hasFirebase){
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

android {
    namespace = "com.ispmanager.app"
    compileSdk = 35

    defaultConfig {
        buildConfigField("boolean", "HAS_FIREBASE", hasFirebase.toString())
        applicationId = "com.ispmanager.app"
        minSdk = 31
        // One universal APK; preserve the current package and signing identity.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
        targetSdk = 35
        // A release build passes -PversionCode and -PversionName (see .github/workflows/release-apk.yml).
        // Every other build keeps the old values.
        versionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: 2
        versionName = providers.gradleProperty("versionName").orNull
            ?: ("1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0"))
        buildConfigField("String", "SERVER_URL", "\"https://aramtek.tech\"")
        buildConfigField("String", "OWNER_WHATSAPP", "\"963937017967\"")
    }

    // The release key is never in the repository. CI hands it over through the environment; without it
    // (a local build, the debug workflow) the release build is simply left unsigned.
    signingConfigs {
        val keystoreFile = System.getenv("ARAMTEK_KEYSTORE_FILE")
        if (!keystoreFile.isNullOrBlank()) {
            create("release") {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("ARAMTEK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ARAMTEK_KEY_ALIAS")
                keyPassword = System.getenv("ARAMTEK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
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
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "META-INF/versions/*/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(platform("com.google.firebase:firebase-bom:33.16.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // Keep FragmentActivity compatible with ActivityResultRegistry permission codes.
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // SNMPv3 USM: rely on a maintained implementation, not custom cryptography.
    implementation("org.snmp4j:snmp4j:3.13.1")
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // Android's org.json is only a stub on the JVM, so unit tests that build JSON need the real library.
    testImplementation("org.json:json:20231013")
}
