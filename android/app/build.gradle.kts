import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
}

// Release-подпись: TRAINCHAT_KEYSTORE_PROPERTIES задаёт абсолютный путь к
// properties-файлу. Без переменной пробуем android/keystore.properties,
// keystore.properties в корне репозитория и ~/.trainchat/secrets/keystore.properties.
// Debug остаётся неподписанным; полный набор
// свойств требуется только для release-задач (fail-closed ниже).
val keystorePropertiesFile = System.getenv("TRAINCHAT_KEYSTORE_PROPERTIES")
    ?.let(::File)
    ?: listOf(
        rootProject.file("keystore.properties"),
        rootProject.file("../keystore.properties"),
        File(System.getProperty("user.home"), ".trainchat/secrets/keystore.properties"),
    ).firstOrNull { it.isFile }
        ?: rootProject.file("keystore.properties")

val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
val configuredKeystoreFile = keystoreProperties.getProperty("storeFile")?.let(::File)
val keystoreFile = configuredKeystoreFile?.let {
    if (it.isAbsolute) it else rootProject.file(it)
}

val requiredKeystoreKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val failClosedReleaseCheck: () -> Unit = {
    if (!keystorePropertiesFile.isFile) {
        throw GradleException(
            "keystore.properties не найден: release-сборка без подписи запрещена. " +
                "Задайте TRAINCHAT_KEYSTORE_PROPERTIES или положите файл в " +
                "android/keystore.properties / keystore.properties в корне репозитория.",
        )
    }
    requiredKeystoreKeys.forEach { key ->
        if (keystoreProperties.getProperty(key).isNullOrBlank()) {
            throw GradleException("keystore.properties: не задано свойство $key")
        }
    }
    if (keystoreFile?.isFile != true) {
        throw GradleException("keystore.properties: файл ключа не найден: ${keystoreFile?.path}")
    }
}

// Проверяем фактический task graph: debug/IDE-синк не должны падать из-за
// отсутствующего release-ключа, но packageRelease/bundleRelease без подписи
// недопустимы.
gradle.taskGraph.whenReady {
    val packagesRelease = allTasks.any { task ->
        task.name.startsWith("packageRelease") || task.name.startsWith("bundleRelease")
    }
    if (packagesRelease) failClosedReleaseCheck()
}

android {
    namespace = "dev.trainchat.app"
    compileSdk = 36
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "dev.trainchat.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "3.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    signingConfigs {
        create("release") {
            storeFile = keystoreFile
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
            // v1 не нужен при minSdk 31; v2+v3 включаем вместе для
            // ротации ключа на Android 9+ (проверяется в verify-release-apk-rust.sh).
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isProfileable = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        // R02/R03: JVM-тесты чистой логики и MediaSession-адаптера. Методы
        // android.jar-заглушек возвращают значения по умолчанию (SparseBooleanArray
        // в Media3 FlagSet), без Robolectric и эмулятора.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.camera:camera-core:1.7.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // MEDIA-04: MediaSessionService/DefaultMediaNotification (в media3-ui не входит).
    implementation("androidx.media3:media3-session:1.11.1")

    // R02: JVM-тесты чистой логики HotspotState (без Android-зависимостей и Robolectric).
    testImplementation("junit:junit:4.13.2")

    // B01: минимальный device test подтверждает target package, запуск NativeActivity
    // и загрузку Rust JNI на чистом API 31/36 AVD.
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
