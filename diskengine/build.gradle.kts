plugins { alias(libs.plugins.android.library) }

val diskCppDir = providers.gradleProperty("diskCppDir")
    .orElse(rootProject.file("diskinfer/src/llama.cpp-fork").absolutePath)

android {
    namespace = "com.pocketai.diskengine"
    compileSdk = 36
    ndkVersion = "29.0.13113456"
    defaultConfig {
        minSdk = 33
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                targets += "ai-chat-disk"
                arguments += "-DDISK_LLAMA_SRC=${diskCppDir.get()}"
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
}
