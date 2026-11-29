plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.solassistant.kpvmqr"
    minSdk = 26
    targetSdk = 36
    versionCode = 4
    versionName = "3.1.0"
    // Galaxy A12 runs 64-bit Android; one ABI keeps the APK small.
    ndk { abiFilters += listOf("arm64-v8a") }
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures { buildConfig = true }
  // .onnx / .litertlm files must not be compressed in the APK (memory-mapped at runtime).
  androidResources { noCompress += listOf("onnx", "litertlm") }
  packaging { jniLibs { useLegacyPackaging = false } }
  lint {
    abortOnError = false
    checkReleaseBuilds = false
  }
}

dependencies {
  // sherpa-onnx 1.13.7 (ASR + VAD + Piper TTS + onnxruntime), arm64-only build of the official AAR.
  implementation(files("libs/sherpa-onnx-1.13.7-arm64.aar"))
  implementation(libs.litertlm.android)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.commons.compress)
  // Video subtitle burn-in (hardware H.264 encode + GL text overlay).
  implementation(libs.media3.transformer)
  implementation(libs.media3.effect)
  implementation(libs.media3.common)
  testImplementation(libs.junit)
}
