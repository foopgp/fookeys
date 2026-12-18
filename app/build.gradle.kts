import java.util.Properties

plugins {
    id("com.android.application")
}

val appVersionCode = 1
val appVersionName = "0.1.0"

// A build made only to be tried: -Ptry=d1 gives 0.1.0d1.
val trial: String = (findProperty("try") as String?)?.let { it } ?: ""

android {
    namespace = "org.foopgp.fookeys"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.foopgp.fookeys"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName + trial
    }

    // The upload key, when this machine holds one: keystore.properties sits
    // beside the sources, never committed, with storeFile, storePassword,
    // keyAlias and keyPassword. Google Play signs what it distributes.
    val upload: Properties? =
        rootProject.file("keystore.properties").takeIf { it.isFile }?.let { file ->
            Properties().apply { file.inputStream().use { load(it) } }
        }
    signingConfigs {
        upload?.let { held ->
            create("upload") {
                storeFile = rootProject.file(held.getProperty("storeFile").trim())
                storePassword = held.getProperty("storePassword")
                keyAlias = held.getProperty("keyAlias").trim()
                keyPassword = held.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("upload")
                ?: signingConfigs.getByName("debug").also {
                    logger.warn("fookeys: no keystore.properties, the release is signed with the DEBUG key")
                }
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        getByName("debug") {
            applicationIdSuffix = ".dev"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
