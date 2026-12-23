plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    buildFeatures { buildConfig = true }
    namespace = "com.forkedlab.skysurf"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.forkedlab.skysurf"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "TESTS", "true")
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        getByName("release") {
            buildConfigField("boolean", "TESTS", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // The test build at full speed: Android runs a debuggable app without optimizing it.
        create("demo") {
            initWith(getByName("debug"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "TESTS", "true")
            matchingFallbacks += "debug"
        }
    }
    sourceSets { getByName("demo") { java.srcDir("src/debug/java"); manifest.srcFile("src/debug/AndroidManifest.xml") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
}
