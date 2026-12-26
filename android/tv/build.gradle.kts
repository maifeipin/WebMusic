plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.maifeipin.webmusic.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.maifeipin.webmusic.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = providers.gradleProperty("appVersionCode").orElse("3").get().toInt()
        versionName = providers.gradleProperty("appVersionName").orElse("1.1.1").get()
        buildConfigField("boolean", "IS_TV", "true")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a"))
        }
    }

    flavorDimensions += listOf("engine")
    productFlavors {
        create("lite") {
            dimension = "engine"
            buildConfigField("String", "PLAYER_FLAVOR", "\"lite\"")
            buildConfigField("boolean", "HAS_LIBVLC", "false")
        }
        create("full") {
            dimension = "engine"
            buildConfigField("String", "PLAYER_FLAVOR", "\"full\"")
            buildConfigField("boolean", "HAS_LIBVLC", "true")
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../app/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val storePath = providers.gradleProperty("releaseStoreFile")
                .orElse(providers.environmentVariable("WEBMUSIC_RELEASE_STORE_FILE"))
                .orNull
            val storePass = providers.gradleProperty("releaseStorePassword")
                .orElse(providers.environmentVariable("WEBMUSIC_RELEASE_STORE_PASSWORD"))
                .orNull
            val alias = providers.gradleProperty("releaseKeyAlias")
                .orElse(providers.environmentVariable("WEBMUSIC_RELEASE_KEY_ALIAS"))
                .orNull
            val keyPass = providers.gradleProperty("releaseKeyPassword")
                .orElse(providers.environmentVariable("WEBMUSIC_RELEASE_KEY_PASSWORD"))
                .orNull
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "../app/proguard-rules.pro"
            )
            val releaseCfg = signingConfigs.getByName("release")
            if (releaseCfg.storeFile != null) {
                signingConfig = releaseCfg
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation("junit:junit:4.13.2")

    // 与手机端 :app 共享全部 :core:* 业务、播放与过渡 UI 能力
    implementation(project(":core:ui"))
    // LibVLC 仅经独立 :core:video-vlc 编入 TV Full 变体，TV Lite 变体彻底零依赖
    "fullImplementation"(project(":core:video-vlc"))

    debugImplementation(libs.androidx.ui.tooling)
}
