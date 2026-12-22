plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

// Multi-architecture variants (V0.4.9). CI passes e.g.
//   -PleafhostAbis=armeabi-v7a -PleafhostPython=3.11
//   -PleafhostAbis=arm64-v8a,armeabi-v7a,x86,x86_64 -PleafhostPython=3.11  (universal)
// Chaquopy: Python 3.12+ is 64-bit only (arm64-v8a/x86_64); the 32-bit
// ABIs (armeabi-v7a/x86) require Python 3.11. One Chaquopy version per APK,
// so the universal APK uses Python 3.11 for every slice.
val leafhostAbis: List<String> = (project.findProperty("leafhostAbis") as String?)
    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
    ?: listOf("arm64-v8a")
val leafhostPython: String =
    (project.findProperty("leafhostPython") as String?)?.trim() ?: "3.13"
val knownAbis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
require(leafhostAbis.all { it in knownAbis }) {
    "leafhostAbis must be a comma list of $knownAbis, got $leafhostAbis"
}
require(leafhostPython in setOf("3.11", "3.13")) {
    "leafhostPython must be 3.11 (32-bit/universal) or 3.13 (64-bit), got $leafhostPython"
}
require(leafhostPython == "3.11" || leafhostAbis.none { it == "armeabi-v7a" || it == "x86" }) {
    "32-bit ABIs (armeabi-v7a/x86) require Python 3.11; Chaquopy Python $leafhostPython is 64-bit only"
}
println("LeafHost variant: ABIs=$leafhostAbis Python=$leafhostPython")

android {
    namespace = "com.j4k.leafhost"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.j4k.leafhost"
        minSdk = 26
        targetSdk = 35
        versionCode = 26
        versionName = "0.6.0"

        ndk {
            abiFilters += leafhostAbis
        }
        buildConfigField("String", "PYTHON_VERSION", "\"$leafhostPython\"")
        buildConfigField("String", "LEAFHOST_ABIS", "\"${leafhostAbis.joinToString(",")}\"")
        // nodejs-mobile v18.20.4 ships libnode.so for these ABIs only
        // (verified from the release: armeabi-v7a, arm64-v8a, x86_64).
        // There is NO 32-bit x86 libnode, so JavaScript/TypeScript bots
        // cannot run on x86; Python/Java bots still work there.
        buildConfigField("String", "NODE_ABIS", "\"arm64-v8a,armeabi-v7a,x86_64\"")
        // PHP CLI (libphp.so + dependency closure) is fetched in CI by
        // tools/fetch-php.py from the official Termux repository,
        // which builds PHP for aarch64/arm/i686/x86_64 - all four
        // LeafHost ABIs. PhpRunner still verifies the extracted
        // libphp.so at runtime before claiming PHP is available.
        buildConfigField("String", "PHP_ABIS", "\"arm64-v8a,armeabi-v7a,x86,x86_64\"")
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

    buildFeatures {
        buildConfig = true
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
        // CI must provide the matching Python on PATH (setup-python in
        // workflow), major.minor exactly: 3.13 for 64-bit builds, 3.11
        // for 32-bit and universal builds.
        version = leafhostPython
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
            // aiohttp 3.10.10 has Chaquopy wheels for cp311 (all four ABIs)
            // and cp313 (arm64-v8a/x86_64) - verified on chaquo.com/pypi-13.1.
            // Its native deps on cp311 only have older wheels there
            // (multidict 5.1.0, yarl 1.9.3, frozenlist 1.4.0; all inside
            // aiohttp 3.10.10's version ranges), so pin them on 3.11 to
            // stop the resolver chasing newer sdists with no Android wheel.
            // propcache/aiohappyeyeballs/aiosignal/attrs are pure-Python
            // wheels from PyPI on every variant.
            if (leafhostPython == "3.11") {
                install("multidict==5.1.0")
                install("yarl==1.9.3")
                install("frozenlist==1.4.0")
            }
            install("aiohttp==3.10.10")
            install("python-telegram-bot")
            install("beautifulsoup4")
            install("python-dotenv")
            install("schedule")
        }
    }
}
