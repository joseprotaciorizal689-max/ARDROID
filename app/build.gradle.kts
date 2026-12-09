import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }
  ndkVersion = "27.3.13750724"

  val versionPropsFile = rootProject.file("version.properties")
  val versionProps = Properties().apply {
    if (versionPropsFile.isFile) {
      versionPropsFile.inputStream().use { load(it) }
    }
  }
  val defaultVersionCode = versionProps.getProperty("ARDROID_VERSION_CODE")?.toIntOrNull()?.coerceAtLeast(108) ?: 108
  val defaultVersionName = versionProps.getProperty("ARDROID_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.1.0"

  val resolvedVersionCode = providers.gradleProperty("ardroidVersionCode")
    .orElse(providers.environmentVariable("ARDROID_VERSION_CODE"))
    .map { it.toIntOrNull()?.coerceAtLeast(defaultVersionCode) ?: defaultVersionCode }
    .getOrElse(defaultVersionCode)
  val resolvedVersionName = providers.gradleProperty("ardroidVersionName")
    .orElse(providers.environmentVariable("ARDROID_VERSION_NAME"))
    .map { it.ifBlank { defaultVersionName } }
    .getOrElse(defaultVersionName)

  defaultConfig {
    applicationId = "com.aistudio.ardroid.izvgxd"
    minSdk = 24
    targetSdk = 36
    versionCode = resolvedVersionCode
    versionName = resolvedVersionName

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    externalNativeBuild {
      cmake {
        cppFlags += listOf("-std=c++20", "-Wall", "-Wextra")
      }
    }
    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
    }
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
      isMinifyEnabled = false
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
  buildFeatures {
    compose = true
    buildConfig = true
  }
  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
    }
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }
  androidResources {
    noCompress += listOf("xz", "gz", "bz2", "zip")
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

abstract class CompileNativePieExecutablesTask : DefaultTask() {
  @get:InputFile
  abstract val sourceFile: RegularFileProperty

  @get:Input
  abstract val ndkDirPath: Property<String>

  @get:Input
  abstract val targetAbis: ListProperty<String>

  @get:OutputDirectory
  abstract val outputJniLibsDir: DirectoryProperty

  @get:Inject
  abstract val execOperations: ExecOperations

  @TaskAction
  fun compileAllAbis() {
    val ndkRoot = File(ndkDirPath.get())
    val prebuiltRoot = File(ndkRoot, "toolchains/llvm/prebuilt")
    val hostDir = prebuiltRoot.listFiles()?.firstOrNull { it.isDirectory }
      ?: error("NDK LLVM prebuilt directory not found under ${prebuiltRoot.absolutePath}")
    val binDir = File(hostDir, "bin")
    val src = sourceFile.get().asFile
    val outRoot = outputJniLibsDir.get().asFile

    for (abi in targetAbis.get()) {
      val (compilerName, extraFlags) = when (abi) {
        "arm64-v8a" -> "aarch64-linux-android24-clang++" to listOf("-Wl,-z,max-page-size=16384")
        "armeabi-v7a" -> "armv7a-linux-androideabi24-clang++" to emptyList()
        "x86_64" -> "x86_64-linux-android24-clang++" to listOf("-Wl,-z,max-page-size=16384")
        else -> continue
      }
      val winExe = File(binDir, "$compilerName.cmd")
      val compiler = if (winExe.isFile) winExe else File(binDir, compilerName)
      require(compiler.isFile) { "Missing NDK compiler wrapper: ${compiler.absolutePath}" }

      val abiOutDir = File(outRoot, abi).apply { mkdirs() }
      val outBinary = File(abiOutDir, "libardroid_avrcc.so")

      execOperations.exec {
        commandLine(
          listOf(
            compiler.absolutePath,
            "-std=c++20",
            "-O2",
            "-Wall",
            "-Wextra",
            "-fPIE",
            "-pie",
            "-static-libstdc++",
            "-Wl,-s",
          ) + extraFlags + listOf(
            src.absolutePath,
            "-o",
            outBinary.absolutePath,
          )
        )
      }
    }
  }
}

val compileNativePieExecutables = tasks.register<CompileNativePieExecutablesTask>("compileNativePieExecutables") {
  sourceFile.set(layout.projectDirectory.file("src/main/cpp/ardroid_avrcc_main.cpp"))
  ndkDirPath.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.absolutePath })
  targetAbis.set(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
  outputJniLibsDir.set(layout.buildDirectory.dir("generated/ardroidJniLibs"))
}

androidComponents {
  onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
      compileNativePieExecutables,
      CompileNativePieExecutablesTask::outputJniLibsDir,
    )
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
  implementation(libs.commons.compress)
  implementation(libs.xz)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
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
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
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
  "ksp"(libs.moshi.kotlin.codegen)
}
