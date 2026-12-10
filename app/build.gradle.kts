plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.wifimonitor.kqzmtw"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Standard AGP default debug signing (~/.android/debug.keystore)
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

tasks.register("checkAireplayBinaries") {
  group = "verification"
  description = "Verifies that aireplay-ng, aircrack-ng, airmon-ng, hostapd, and all required .so dependencies are present for arm64-v8a."
  val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs").asFile
  val assetsBinDir = layout.projectDirectory.dir("src/main/assets/bin").asFile
  doLast {
    val abi = "arm64-v8a"
    val requiredJniFiles = listOf(
      "libaireplay-ng.so",
      "libaircrack-ng.so",
      "libhostapd.so",
      "libnl-3.so",
      "libnl-genl-3.so",
      "libcrypto.so",
      "libssl.so",
      "libpcre.so",
      "libsqlite3.so",
      "libz.so",
      "libc++_shared.so",
    )
    val requiredAssetFiles = listOf("aireplay-ng", "aircrack-ng", "airmon-ng", "hostapd")

    val abiJniDir = jniLibsDir.resolve(abi)
    val abiAssetsDir = assetsBinDir.resolve(abi)

    val missingJni = requiredJniFiles.filter { name ->
      val f = abiJniDir.resolve(name)
      !f.exists() || f.length() == 0L
    }
    val missingAssets = requiredAssetFiles.filter { name ->
      val f = abiAssetsDir.resolve(name)
      !f.exists() || f.length() == 0L
    }

    val jniList = abiJniDir.listFiles()?.map { "${it.name} (${it.length()} B)" }?.sorted().orEmpty()
    val assetsList = abiAssetsDir.listFiles()?.map { "${it.name} (${it.length()} B)" }?.sorted().orEmpty()

    println("jniLibs/$abi files: $jniList")
    println("assets/bin/$abi files: $assetsList")

    if (missingJni.isNotEmpty() || missingAssets.isNotEmpty()) {
      throw GradleException(
        "Missing required $abi Wi-Fi binaries/libraries! " +
          "Missing jniLibs/$abi: $missingJni; Missing assets/bin/$abi: $missingAssets. " +
          "Run ./scripts/prepare_wifi_bins.sh first.",
      )
    }
    println("checkAireplayBinaries ($abi): PASSED")
  }
}

tasks.register("checkWpsBinaries") {
  group = "verification"
  description = "Reports presence of the WPS toolchain (reaver, wash, pixiewps) for arm64-v8a. Set -PrequireWpsBins=true to fail when files are missing."
  val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs").asFile
  val assetsBinDir = layout.projectDirectory.dir("src/main/assets/bin").asFile
  val requireBins = (findProperty("requireWpsBins") as String?)?.toBoolean() ?: false
  doLast {
    val abi = "arm64-v8a"
    val libs = listOf(
      "libreaver.so", "libwash.so", "libpixiewps.so",
      "libaircrack-ng.so", "libaireplay-ng.so", "libhostapd.so",
    )
    val assets = listOf("reaver", "wash", "pixiewps", "aircrack-ng", "aireplay-ng", "airmon-ng", "hostapd")
    val missing = mutableListOf<String>()
    libs.forEach { name ->
      val file = jniLibsDir.resolve("$abi/$name")
      println("jniLibs/$abi/$name: ${if (file.length() > 0L) "OK (${file.length()} B)" else "MISSING"}")
      if (!file.exists() || file.length() == 0L) missing += "jniLibs/$abi/$name"
    }
    assets.forEach { name ->
      val file = assetsBinDir.resolve("$abi/$name")
      println("assets/bin/$abi/$name: ${if (file.length() > 0L) "OK (${file.length()} B)" else "MISSING (опционально, встроенный движок работает без pixiewps)"}")
      if (!file.exists() || file.length() == 0L) missing += "assets/bin/$abi/$name"
    }
    if (missing.isNotEmpty()) {
      val message = "Не хватает WPS-инструментов: ${missing.joinToString(", ")}. " +
        "Соберите/скопируйте их через ./scripts/fetch_wps_tools.sh. " +
        "Без reaver атака невозможна; pixiewps опционален — встроенный движок Kotlin."
      if (requireBins) throw GradleException(message) else println("checkWpsBinaries: $message")
    } else {
      println("checkWpsBinaries ($abi): PASSED")
    }
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
