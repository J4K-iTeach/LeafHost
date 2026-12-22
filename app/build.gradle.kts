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
        versionCode = 2
        versionName = "0.2.0"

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

    buildTypes {
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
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
        // No pip requirements: standard library only, so the first
        // build cannot fail on native wheel availability.
    }
}
