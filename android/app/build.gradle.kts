plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.buddy.mobile.ai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.buddy.mobile.ai"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val buddyKeystorePath = (findProperty("BUDDY_KEYSTORE_PATH") as? String)
        ?: System.getenv("BUDDY_KEYSTORE_PATH")
    val buddyKeystorePassword = (findProperty("BUDDY_KEYSTORE_PASSWORD") as? String)
        ?: System.getenv("BUDDY_KEYSTORE_PASSWORD")
    val buddyKeyAlias = (findProperty("BUDDY_KEY_ALIAS") as? String)
        ?: System.getenv("BUDDY_KEY_ALIAS")
    val buddyKeyPassword = (findProperty("BUDDY_KEY_PASSWORD") as? String)
        ?: System.getenv("BUDDY_KEY_PASSWORD")

    signingConfigs {
        if (!buddyKeystorePath.isNullOrBlank() &&
            !buddyKeystorePassword.isNullOrBlank() &&
            !buddyKeyAlias.isNullOrBlank() &&
            !buddyKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = file(buddyKeystorePath)
                storePassword = buddyKeystorePassword
                keyAlias = buddyKeyAlias
                keyPassword = buddyKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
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
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:database"))
    implementation(project(":core:network"))
    implementation(project(":core:security"))

    implementation(project(":features:onboarding"))
    implementation(project(":features:dashboard"))
    implementation(project(":features:pairing"))
    implementation(project(":features:conversation"))
    implementation(project(":features:models"))
    implementation(project(":features:memory"))
    implementation(project(":features:settings"))
    implementation(project(":features:subscription"))

    implementation(project(":ai-runtime:model-manager"))
    implementation(project(":ai-runtime:inference-engine"))
    implementation(project(":ai-runtime:inference-scheduler"))
    implementation(project(":ai-runtime:conversation-engine"))
    implementation(project(":ai-runtime:audio-engine"))

    implementation(project(":robot-connectivity:ble"))
    implementation(project(":robot-connectivity:wifi"))
    implementation(project(":robot-connectivity:websocket"))
    implementation(project(":robot-connectivity:protocol"))

    implementation(project(":llama-jni"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
