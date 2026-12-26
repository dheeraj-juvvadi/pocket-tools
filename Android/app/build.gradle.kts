import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Owner builds opt into the signed distribution channel. Only a read-only URL
// and a public verification key enter the APK. There is no upload credential.
val releaseHome = file(providers.environmentVariable("POCKET_RELEASE_HOME").orNull
    ?: (System.getProperty("user.home") + "/.local/share/pocket-tools"))
val feedConfig = releaseHome.resolve("feeds.json").takeIf { it.isFile }?.let { JsonSlurper().parse(it) as Map<*,*> }
val endpoint = feedConfig?.let { "https://" + it["account"] + ".blob.core.windows.net/" + it["prefix"] + "-apps/" } ?: ""
val access = feedConfig?.get("apps")?.toString().orEmpty()
val verifyKey = if (feedConfig == null) "" else releaseHome.resolve("signing/android.pub").readText().trim()
require(listOf(endpoint,access,verifyKey).all { it.all { c -> c.isLetterOrDigit() || c in "/-=+&%_.:" } })

android {
    namespace = "dev.dheeraj.pocket"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.dheeraj.pocket"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.2.1"
        buildConfigField("String", "UPDATE_ROOT", "\"" + endpoint + "\"")
        buildConfigField("String", "UPDATE_READ", "\"" + access + "\"")
        buildConfigField("String", "UPDATE_KEY", "\"" + verifyKey + "\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    flavorDimensions += "edition"
    productFlavors {
        create("lite") {
            dimension = "edition"
            applicationIdSuffix = ".lite"
            versionNameSuffix = "-lite"
        }
        create("full") {
            dimension = "edition"
            ndk { abiFilters += "arm64-v8a" }
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.zip.so"
        }
        resources.excludes += listOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(compose)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    // Lite shares the Play services model. Full can extract text immediately on a fresh, offline phone.
    "liteImplementation"("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    "fullImplementation"("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    "fullImplementation"("io.github.junkfood02.youtubedl-android:library:0.18.1")
    "fullImplementation"("com.google.mlkit:genai-prompt:1.0.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation(compose)
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
