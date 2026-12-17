import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

val selfUpdateEnabled = (project.findProperty("selfUpdateEnabled") as? String)?.toBooleanStrictOrNull() ?: true
val splitAbis = (project.findProperty("splitAbis") as? String)?.toBooleanStrictOrNull() ?: false
val allAbis = (project.findProperty("allAbis") as? String)?.toBooleanStrictOrNull() ?: false
val universalApk = (project.findProperty("universalApk") as? String)?.toBooleanStrictOrNull() ?: false

android {
  namespace = "com.bansify.browser"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.bansify.browser"
    minSdk = 24
    targetSdk = 36
    // CI passes -PversionCode / -PversionName; local builds keep the defaults.
    versionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull() ?: 3
    versionName = (project.findProperty("versionName") as? String)?.takeIf { it.isNotBlank() } ?: "1.1.0-tv1"
    buildConfigField("boolean", "SELF_UPDATE_ENABLED", selfUpdateEnabled.toString())
    buildConfigField("String", "ENGINE_VARIANT", "\"geckoview\"")

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    // Local builds keep arm64-v8a (+ x86_64 on debug) for fast iteration.
    // CI passes -PsplitAbis=true for per-ABI + universal APKs, or -PallAbis=true for multi-ABI AABs.
    if (!splitAbis && !allAbis) {
      ndk {
        abiFilters += listOf("arm64-v8a")
      }
    }
  }

  if (splitAbis) {
    splits {
      abi {
        isEnable = true
        reset()
        include("arm64-v8a", "armeabi-v7a")
        isUniversalApk = universalApk
      }
    }
  }

  androidResources {
    localeFilters += listOf("en", "hi", "mr", "bn", "gu", "kn", "ta", "te")
  }

  // Release signing comes from the environment (CI secrets); a missing keystore only
  // affects assembleRelease, never assembleDebug. Debug builds use the standard
  // ~/.android/debug.keystore that the Android Gradle Plugin creates on first use.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH")
      if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
        storeFile = file(keystorePath)
        storePassword = System.getenv("KEYSTORE_PASSWORD") ?: System.getenv("STORE_PASSWORD")
        keyAlias = System.getenv("KEY_ALIAS") ?: "upload"
        keyPassword = System.getenv("KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    release {
      isCrunchPngs = true
      // R8 trims code and unused resources; rules for Room, Compose, GeckoView and JS bridges
      // live in proguard-rules.pro.
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Signed only when KEYSTORE_PATH points at a real keystore (CI release builds).
      if (signingConfigs.getByName("release").storeFile != null) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
    debug {
      // Default debug signing: no committed keystore required.
      if (!splitAbis && !allAbis) {
        ndk {
          abiFilters += listOf("x86_64")
        }
      }
    }
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
    resources {
      excludes += setOf(
        "META-INF/*.version",
        "META-INF/proguard/*",
        "META-INF/com.android.tools/**",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "META-INF/AL2.0",
        "META-INF/LGPL2.1",
        "DebugProbesKt.bin",
        "kotlin-tooling-metadata.json"
      )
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
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all {
        it.systemProperty(
          "robolectric.dependency.repo.url",
          "https://maven-central.storage-download.googleapis.com/maven2"
        )
      }
    }
  }
  lint {
    baseline = file("lint-baseline.xml")
    checkReleaseBuilds = false
    // Regional locales intentionally fall back to English (res/values/strings.xml) for new strings.
    disable += "MissingTranslation"
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

abstract class StripInstallPackagesPermissionTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val mergedManifest: RegularFileProperty

  @get:OutputFile
  abstract val updatedManifest: RegularFileProperty

  @TaskAction
  fun stripPermission() {
    val content = mergedManifest.get().asFile.readText(Charsets.UTF_8)
    val stripped = content.replace(
      Regex("""\s*<uses-permission\s+android:name="android\.permission\.REQUEST_INSTALL_PACKAGES"\s*/>"""),
      ""
    )
    updatedManifest.get().asFile.writeText(stripped, Charsets.UTF_8)
  }
}

if (!selfUpdateEnabled) {
  androidComponents.onVariants { variant ->
    val taskName = "stripInstallPackagesPermission${variant.name.replaceFirstChar { it.uppercase() }}"
    val taskProvider = tasks.register<StripInstallPackagesPermissionTask>(taskName)
    variant.artifacts.use(taskProvider)
      .wiredWithFiles(
        StripInstallPackagesPermissionTask::mergedManifest,
        StripInstallPackagesPermissionTask::updatedManifest
      )
      .toTransform(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST)
  }
}

tasks.register("verifyReleaseApkSize") {
  group = "verification"
  description = "Verifies that built release APKs stay within their size budgets."
  mustRunAfter("assembleRelease")
  val releaseDirProvider = layout.buildDirectory.dir("outputs/apk/release")
  val expectSplitAbis = splitAbis
  val allowUniversalApk = universalApk
  doLast {
    val releaseDir = releaseDirProvider.get().asFile
    val apks = releaseDir.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList()
    check(apks.isNotEmpty()) { "No release APK found in ${releaseDir.absolutePath}. Run assembleRelease first." }
    if (expectSplitAbis && !allowUniversalApk) {
      check(apks.none { it.name.contains("universal", ignoreCase = true) }) {
        "FAIL: Unexpected universal APK generated when universalApk=false."
      }
    }
    apks.forEach { apk ->
      val isUniversal = apk.name.contains("universal", ignoreCase = true)
      val limitMb = if (isUniversal) 360L else 110L
      val limitBytes = limitMb * 1024L * 1024L
      val sizeBytes = apk.length()
      val sizeMb = "%.2f".format(sizeBytes / (1024.0 * 1024.0))
      println("Release APK ${apk.name}: $sizeMb MB ($sizeBytes bytes, limit $limitMb.00 MB)")
      check(sizeBytes <= limitBytes) {
        "FAIL: Release APK ${apk.name} is $sizeMb MB, exceeding the $limitMb MB limit!"
      }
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

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  // Built-in offline speech recognition for TV boxes without a usable RecognitionService.
  implementation("com.alphacephei:vosk-android:0.3.75")
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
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
  // implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.mlkit.barcode.scanning)
  // Removed in Phase 1: translation delegated to Firefox WebExtensions
  // implementation(libs.mlkit.translate)
  // implementation(libs.mlkit.language.id)
  implementation(libs.geckoview)
  // implementation(libs.coil.compose) // disabled: it pulled okhttp 4.12 into a minified release and broke startup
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
  "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
