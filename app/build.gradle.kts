import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

ktlint {
    android.set(false)
    filter {
        exclude("**/build/**")
        exclude("**/generated/**")
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    baseline = file("$rootDir/config/detekt/baseline.xml")
    parallel = true
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}

// Release без подписи собирался «успешно» и давал APK, который не установится
// поверх предыдущей версии. Лучше упасть сразу и явно.
// Проверяем фактический граф задач, а не имена в командной строке: `build`,
// `assemble` и сокращения Gradle тоже собирают release-вариант.
val requiredKeystoreKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val failClosedReleaseCheck: () -> Unit = {
    if (!keystorePropertiesFile.exists()) {
        throw GradleException(
            "keystore.properties не найден: release-сборка без подписи запрещена",
        )
    }
    requiredKeystoreKeys.forEach { key ->
        if (keystoreProperties.getProperty(key).isNullOrBlank()) {
            throw GradleException("keystore.properties: не задано свойство $key")
        }
    }
    val store = rootProject.file(keystoreProperties.getProperty("storeFile")!!)
    if (!store.exists()) {
        throw GradleException("keystore.properties: файл ключа не найден: ${store.path}")
    }
}

gradle.taskGraph.whenReady {
    val packagesRelease = allTasks.any { task ->
        task.name.startsWith("packageRelease") || task.name.startsWith("bundleRelease")
    }
    if (packagesRelease) failClosedReleaseCheck()
}

dependencyLocking {
    lockAllConfigurations()
}

android {
    namespace = "dev.trainchat"
    compileSdk = 37
    compileSdkMinor = 1
    // Фиксируем build-tools: apksigner/aapt2 не должны меняться незаметно.
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.trainchat"
        minSdk = 31
        targetSdk = 36
        versionCode = 36
        versionName = "2.4.0"
        // Инструментированные тесты (app/src/androidTest) гоняются на
        // эмуляторе; runner нужен androidx.test:runner на androidTest-classpath.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            // Полнота свойств проверяется в failClosedReleaseCheck только для
            // release-задач: неполный файл не должен ломать debug/IDE-синк.
            create("release") {
                storeFile = keystoreProperties.getProperty("storeFile")
                    ?.let { rootProject.file(it) }
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                // v3: ротация/смена ключа без потери обновлений на Android 9+.
                // v1 не нужен при minSdk 31, v2/v3 ставим вместе.
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            versionNameSuffix = "-dev"
        }
        release {
            // G: R8 + shrinkResources. Правила — в proguard-rules.pro;
            // после включения обязателен полный E2E на устройстве.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                null
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Явный jvmTarget: без него Kotlin и Java могут разъехаться по версии
    // байткода при смене toolchain в IDE/CI.
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.serialization.cbor)
    implementation(libs.kotlinx.serialization.json)
    // Явно, чтобы прод не тянул 1.9.0 транзитивно при тестах на 1.11.0.
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.exifinterface)
    implementation(libs.zxing.core)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Инструментированные тесты: Compose UI на настоящем устройстве/эмуляторе.
    // BOM нужен явно: androidTestImplementation не наследует platform() из
    // implementation, и ui-test-junit4 остаётся без версии.
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
