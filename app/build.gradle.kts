plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

android {
    namespace = "com.j4k.leafhost"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.j4k.leafhost"
        minSdk = 26
        targetSdk = 35
        versionCode = 21
        versionName = "0.4.7"

        // LeafHost targets current 64-bit phones (Samsung A05 class).
        // Python 3.13 and libnode are 64-bit only here.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // libnode.so needs the shared C++ runtime packaged.
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("CMakeLists.txt")
            version = "3.22.1"
        }
    }
    ndkVersion = "27.2.12479018"

    // Permanent signing: CI provides KEYSTORE_PATH + passwords via GitHub
    // Secrets so every build has the SAME signature and updates install
    // over. Without env vars (local dev only) falls back to debug signing.
    signingConfigs {
        create("permanent") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "leafhost"
                keyPassword = System.getenv("KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            } else {
                println("WARNING: KEYSTORE_PATH not set - debug signing fallback (local dev only, updates will not install over CI builds)")
            }
        }
    }

    buildTypes {
        debug {
            if (!System.getenv("KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("permanent")
            }
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            if (!System.getenv("KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("permanent")
            }
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

chaquopy {
    defaultConfig {
        // CI must provide Python 3.13 on PATH (setup-python in workflow),
        // matching this version exactly (major.minor).
        version = "3.13"
        // Bundled bot packages (build-time pip). Pure-Python packages come
        // from PyPI; aiohttp's native deps (multidict/yarl/frozenlist) come
        // from Chaquopy's Android wheel index, so aiohttp is pinned to the
        // version with a cp313 arm64 wheel there (3.10.10).
        // NOT bundled: aiogram (pydantic-core native, no Chaquopy wheel)
        // and discord.py (audioop-lts native, no Chaquopy wheel). The
        // in-app pip installer can still install discord.py (voice helper
        // skipped) and other pure-Python packages at runtime.
        // Estimated APK growth: about +5-8 MB.
        pip {
            install("requests")
            install("httpx>=0.27,<0.29")
            install("aiohttp==3.10.10")
            install("python-telegram-bot")
            install("beautifulsoup4")
            install("python-dotenv")
            install("schedule")
        }
    }
}
