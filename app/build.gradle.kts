import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.rc.tools.v2"
    minSdk = 24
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
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  fun extractCertSha256(keystoreBytes: ByteArray?, storePass: String?, keyAlias: String): String {
    if (keystoreBytes == null || storePass == null) return ""
    return try {
      val ks = KeyStore.getInstance(KeyStore.getDefaultType())
      ByteArrayInputStream(keystoreBytes).use { ks.load(it, storePass.toCharArray()) }
      val cert = ks.getCertificate(keyAlias)
        ?: ks.aliases().toList().firstOrNull()?.let { ks.getCertificate(it) }
        ?: return ""
      val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
      digest.joinToString("") { "%02X".format(it) }
    } catch (_: Exception) {
      ""
    }
  }

  val debugKeystoreBytes: ByteArray? = run {
    val ksFile = file("${rootDir}/debug.keystore")
    val b64File = file("${rootDir}/debug.keystore.base64")
    when {
      ksFile.exists() -> ksFile.readBytes()
      b64File.exists() -> runCatching {
        Base64.getMimeDecoder().decode(b64File.readText().trim())
      }.getOrNull()
      else -> null
    }
  }
  val debugSignerSha256 = extractCertSha256(debugKeystoreBytes, "android", "androiddebugkey")

  val releaseKeystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
  val releaseKeystoreFile = file(releaseKeystorePath)
  val releaseSignerSha256 = if (releaseKeystoreFile.exists()) {
    extractCertSha256(releaseKeystoreFile.readBytes(), System.getenv("STORE_PASSWORD"), "upload")
  } else {
    ""
  }

  fun sha256HexBytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02X".format(it) }
  }

  fun xorHex(plain: String, maskBytes: ByteArray): String {
    val src = plain.toByteArray(Charsets.UTF_8)
    val out = ByteArray(src.size)
    for (i in src.indices) {
      out[i] = (src[i].toInt() xor maskBytes[i % maskBytes.size].toInt()).toByte()
    }
    return out.joinToString("") { "%02X".format(it) }
  }

  val stringsXmlFile = file("src/main/res/values/strings.xml")
  val expectedStringKeys = listOf(
    "app_name",
    "nav_home",
    "nav_history",
    "nav_web",
    "nav_ranges",
    "nav_otp_api",
    "create_account",
    "web_count_label",
    "input_range_label",
    "input_password_label",
    "api_key_label",
    "base_url_label",
    "balance_title",
    "request_number",
    "waiting_otp",
    "copy_success",
    "target_url_display",
    "setup_incomplete_warning",
    "nav_profile"
  )
  val stringsDigest: String = run {
    val map = mutableMapOf<String, String>()
    if (stringsXmlFile.exists()) {
      val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsXmlFile)
      val nodes = doc.getElementsByTagName("string")
      for (i in 0 until nodes.length) {
        val el = nodes.item(i)
        val nameAttr = el.attributes?.getNamedItem("name")?.nodeValue ?: continue
        map[nameAttr] = el.textContent ?: ""
      }
    }
    val joined = expectedStringKeys.joinToString("|") { key -> "$key=${map[key].orEmpty()}" }
    sha256HexBytes(joined.toByteArray(Charsets.UTF_8))
  }

  val trackedAssetPaths = listOf(
    "src/main/res/drawable/app_icon_art.png",
    "src/main/res/drawable/img_hero_banner.jpg",
    "src/main/res/font/jetbrains_mono.ttf",
    "src/main/res/font/plus_jakarta_sans.ttf",
    "src/main/res/font/space_grotesk.ttf",
    "src/main/res/mipmap-mdpi/ic_launcher.png",
    "src/main/res/mipmap-mdpi/ic_launcher_round.png",
    "src/main/res/mipmap-hdpi/ic_launcher.png",
    "src/main/res/mipmap-hdpi/ic_launcher_round.png",
    "src/main/res/mipmap-xhdpi/ic_launcher.png",
    "src/main/res/mipmap-xhdpi/ic_launcher_round.png",
    "src/main/res/mipmap-xxhdpi/ic_launcher.png",
    "src/main/res/mipmap-xxhdpi/ic_launcher_round.png",
    "src/main/res/mipmap-xxxhdpi/ic_launcher.png",
    "src/main/res/mipmap-xxxhdpi/ic_launcher_round.png"
  )
  val mediaDigest: String = run {
    val md = MessageDigest.getInstance("SHA-256")
    trackedAssetPaths.forEach { rel ->
      val f = file(rel)
      md.update(rel.toByteArray(Charsets.UTF_8))
      if (f.exists()) {
        md.update(f.readBytes())
      }
    }
    md.digest().joinToString("") { "%02X".format(it) }
  }

  val cfgMaskBytes: ByteArray = MessageDigest.getInstance("SHA-256")
    .digest("com.rc.tools.v2|$stringsDigest|$mediaDigest".toByteArray(Charsets.UTF_8))
  val cfgMaskHex: String = cfgMaskBytes.joinToString("") { "%02X".format(it) }

  val debugCfgP = xorHex(debugSignerSha256, cfgMaskBytes)
  val releaseCfgP = xorHex(releaseSignerSha256, cfgMaskBytes)
  val cfgR = xorHex(stringsDigest, cfgMaskBytes)
  val cfgM = xorHex(mediaDigest, cfgMaskBytes)

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      buildConfigField("String", "CFG_P", "\"$releaseCfgP\"")
      buildConfigField("String", "CFG_R", "\"$cfgR\"")
      buildConfigField("String", "CFG_M", "\"$cfgM\"")
      buildConfigField("String", "CFG_K", "\"$cfgMaskHex\"")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      isCrunchPngs = false
      isMinifyEnabled = false
      isShrinkResources = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      buildConfigField("String", "CFG_P", "\"$debugCfgP\"")
      buildConfigField("String", "CFG_R", "\"$cfgR\"")
      buildConfigField("String", "CFG_M", "\"$cfgM\"")
      buildConfigField("String", "CFG_K", "\"$cfgMaskHex\"")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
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
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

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
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.webkit)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  implementation(libs.converter.moshi)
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
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  implementation(libs.retrofit)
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
  "ksp"(libs.moshi.kotlin.codegen)
}
