plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.maifeipin.webmusic"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.maifeipin.webmusic"
        minSdk = 26
        targetSdk = 34
        versionCode = providers.gradleProperty("appVersionCode").orElse("3").get().toInt()
        versionName = providers.gradleProperty("appVersionName").orElse("1.1.1").get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a"))
        }
    }

    flavorDimensions += listOf("device", "engine")
    productFlavors {
        create("mobile") {
            dimension = "device"
            buildConfigField("boolean", "IS_TV", "false")
        }
        create("tv") {
            dimension = "device"
            applicationIdSuffix = ".tv"
            buildConfigField("boolean", "IS_TV", "true")
        }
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
            storeFile = file("debug.keystore")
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
                "proguard-rules.pro"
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
        // 应用内更新需要读取 BuildConfig.VERSION_CODE / VERSION_NAME 与 DEBUG 标记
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
            // 保留所有架构动态库并使用未压缩对齐
            useLegacyPackaging = false
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation("junit:junit:4.13.2")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.browser)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    // Media3 播放内核与 Session 后台服务（Lite / Full 共享 FFmpeg 音频软解扩展）
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.jellyfin.media3.ffmpeg.decoder)
    // LibVLC 仅编入 Full 变体，Lite 变体彻底零依赖、零原生库、零 DEX 引用
    "fullImplementation"(libs.libvlc.all)

    // 网络与 API
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.coil.compose)
    implementation(libs.zxing.core)

    debugImplementation(libs.androidx.ui.tooling)
}
