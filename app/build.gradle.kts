import java.io.FileInputStream
import java.util.Properties
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.androidx.baselineprofile)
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
    parallel = true
}

// Release credentials stay outside the checkout by default. An environment
// override supports CI and isolated build environments without committing
// credentials or relying on a project-local ignored file.
val keystorePropertiesFile = File(
    System.getenv("TRAINCHAT_KEYSTORE_PROPERTIES")
        ?: File(System.getProperty("user.home"), ".trainchat/secrets/keystore.properties").path,
)
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}
val configuredKeystoreFile = keystoreProperties.getProperty("storeFile")?.let(::File)
val keystoreFile = configuredKeystoreFile?.let {
    if (it.isAbsolute) it else rootProject.file(it)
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
    if (keystoreFile?.exists() != true) {
        throw GradleException("keystore.properties: файл ключа не найден: ${keystoreFile?.path}")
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
        // API 37 requires a separate local-network permission migration for LAN pairing.
        //noinspection OldTargetApi
        targetSdk = 36
        versionCode = 42
        versionName = "2.4.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            // Полнота свойств проверяется в failClosedReleaseCheck только для
            // release-задач: неполный файл не должен ломать debug/IDE-синк.
            create("release") {
                storeFile = keystoreFile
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
            // Можно установить debug-сборку рядом с подписанным релизом на AVD.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
            enableUnitTestCoverage = true
            enableAndroidTestCoverage = true
        }
        release {
            // G: R8 + shrinkResources. Правила — в proguard-rules.pro;
            // после включения обязателен полный E2E на устройстве.
            isMinifyEnabled = true
            isShrinkResources = true
            // Production APK не должен позволять adb-профилирование (profileable).
            isProfileable = false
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
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // Явный jvmTarget: без него Kotlin и Java могут разъехаться по версии
    // байткода при смене toolchain в IDE/CI.
    kotlin {
        jvmToolchain(21)
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // Robolectric's SandboxClassLoader defines classes without a ProtectionDomain,
            // so JaCoCo's agent skips them unless inclnolocationclasses=true. The JDK-only
            // exclusion prevents instrumentation of generated reflection accessors on JDK 9+.
            test.extensions.configure<JacocoTaskExtension> {
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
            // Robolectric/Compose suite is CPU-heavy; split it across worker JVMs
            // and give each one enough heap instead of running every class serially.
            test.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
            test.maxHeapSize = "2g"
            test.testLogging {
                val loggedEvents = mutableListOf("failed", "skipped")
                if (providers.gradleProperty("ciTestProgress").isPresent) {
                    loggedEvents += listOf("started", "passed")
                }
                events(*loggedEvents.toTypedArray())
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    baselineProfile {
        saveInSrc = true
    }

    testCoverage {
        jacocoVersion = libs.versions.jacoco.get()
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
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
    // Override Media3's older transitive Guava until its published metadata advances.
    runtimeOnly(libs.google.guava)
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
