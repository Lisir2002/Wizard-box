plugins {
    id("com.android.library")
}

android {
    namespace = "com.wizard.wmb.idroid"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // iDroid 需要直接执行 nativeLibraryDir 下的 libikernel.so / libfwprep.so 等
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // 仅编译期可见的系统隐藏 API 桩，不能打进 dex
    compileOnly(files("libs/hidden-api.jar"))
    compileOnly(files("libs/androidx-annotation-1.8.1.jar"))
    implementation(files("libs/hiddenapibypass-6.2.jar"))
    implementation(files("libs/shizuku-api-13.1.5.jar"))
    implementation(files("libs/shizuku-shared-13.1.5.jar"))
    implementation(files("libs/shizuku-aidl-13.1.5.jar"))
    implementation(files("libs/shizuku-provider-13.1.5.jar"))
}
