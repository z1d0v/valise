import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val valiseVersion = rootProject.file("../VERSION")
    .takeIf { it.isFile }
    ?.readText()
    ?.trim()
    ?.ifEmpty { "0.1.0" }
    ?: "0.1.0"

fun loadKeystoreProps(): Properties? {
    val candidates = listOf(
        rootProject.file("keystore.properties"),
        file("${System.getProperty("user.home")}/.config/valise/keystore.properties")
    )
    val f = candidates.firstOrNull { it.isFile } ?: return null
    return Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "dev.valise.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.valise.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = valiseVersion
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        val envKs = System.getenv("VALISE_KEYSTORE")
        val props = loadKeystoreProps()
        val ksPath = envKs?.takeIf { it.isNotBlank() } ?: props?.getProperty("storeFile")
        if (!ksPath.isNullOrBlank() && file(ksPath).isFile) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("VALISE_KEYSTORE_PASSWORD")
                    ?: props?.getProperty("storePassword") ?: ""
                keyAlias = System.getenv("VALISE_KEY_ALIAS")
                    ?: props?.getProperty("keyAlias") ?: "valise"
                keyPassword = System.getenv("VALISE_KEY_PASSWORD")
                    ?: props?.getProperty("keyPassword") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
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
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.all {
            it.systemProperty(
                "jna.library.path",
                "${project.projectDir}/src/test/resources/linux-x86-64:${rootProject.projectDir}/../android-core/target/release"
            )
        }
    }

    applicationVariants.all {
        val variant = this
        outputs
            .map { it as com.android.build.gradle.internal.api.BaseVariantOutputImpl }
            .forEach { output ->
                output.outputFileName = "valise-v${variant.versionName}.apk"
            }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("net.java.dev.jna:jna:5.15.0@aar")

    testImplementation("junit:junit:4.13.2")
    testImplementation("net.java.dev.jna:jna:5.15.0")
}
