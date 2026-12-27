import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val sharedVersionName = providers.gradleProperty("homeAlertsVersionName").get()
val sharedVersionParts = sharedVersionName.split(".").map {
    it.toLongOrNull() ?: error("Numeric version required: $sharedVersionName")
}
require(sharedVersionParts.size in 1..2 && sharedVersionParts[0] > 0) {
    "Use MAJOR.MINOR without a leading zero (for example, 1.0)."
}
val majorVersion = sharedVersionParts[0]
val minorVersion = sharedVersionParts.getOrElse(1) { 0L }
require(minorVersion in 0L..9L) {
    "Version minor must be between 0 and 9."
}
val baseVersionCode = (majorVersion * 100L + minorVersion * 10L).toInt()
val isBundleBuild = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
val localDevVersionTag = if (isBundleBuild) {
    ""
} else {
    rootProject.file(".local-dev-version").takeIf { it.isFile }?.readText()?.trim().orEmpty()
}
val effectiveVersionName = if (localDevVersionTag.isNotEmpty()) {
    "$sharedVersionName ($localDevVersionTag)"
} else {
    sharedVersionName
}

android {
    namespace = "com.impostorlabs.alerthub"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.impostorlabs.alerthub"
        minSdk = 26
        targetSdk = 36
        versionCode = baseVersionCode
        versionName = effectiveVersionName
        val defaultServerUrl = providers.gradleProperty("alertHubDefaultServerUrl").orElse("").get()
            .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$defaultServerUrl\"")
    }

    fun signingPassword(name: String): String? {
        val direct = providers.environmentVariable(name).orNull
        val secretPath = providers.environmentVariable("${name}_FILE").orNull
        require(direct == null || secretPath == null) {
            "Configure a signing password value or its file, not both."
        }
        return direct ?: secretPath?.let {
            val secretFile = file(it)
            require(secretFile.isFile) { "Signing password file is unavailable." }
            secretFile.readText(Charsets.UTF_8).removeSuffix("\n").removeSuffix("\r")
        }
    }

    val uploadStore = providers.environmentVariable("ALERT_HUB_KEYSTORE").orNull
        ?: providers.environmentVariable("HOME_ALERTS_KEYSTORE").orNull
    val uploadStorePassword = signingPassword("ALERT_HUB_STORE_PASSWORD")
        ?: signingPassword("HOME_ALERTS_STORE_PASSWORD")
    val uploadAlias = providers.environmentVariable("ALERT_HUB_KEY_ALIAS").orNull
        ?: providers.environmentVariable("HOME_ALERTS_KEY_ALIAS").orNull
    val uploadKeyPassword = signingPassword("ALERT_HUB_KEY_PASSWORD")
        ?: signingPassword("HOME_ALERTS_KEY_PASSWORD")
    val uploadValues = listOf(uploadStore, uploadStorePassword, uploadAlias, uploadKeyPassword)
    require(uploadValues.all { it == null } || uploadValues.all { !it.isNullOrBlank() }) {
        "Configure all four ALERT_HUB (or HOME_ALERTS) signing environment variables, or leave all unset for an unsigned build."
    }
    val uploadSigning = if (uploadValues.all { !it.isNullOrBlank() }) {
        signingConfigs.create("publicUpload") {
            storeFile = file(uploadStore!!)
            storePassword = uploadStorePassword
            keyAlias = uploadAlias
            keyPassword = uploadKeyPassword
        }
    } else null

    buildTypes {
        debug {
            isMinifyEnabled = false
            versionNameSuffix = "-local"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = uploadSigning
            isDebuggable = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.firebase:firebase-messaging:24.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("org.mockito:mockito-core:5.24.0")
    testImplementation("org.json:json:20240303")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty(
        "robolectric.dependency.repo.url",
        System.getenv("ROBOLECTRIC_REPO_URL") ?: "https://maven-central.storage-download.googleapis.com/maven2"
    )
    systemProperty("maven.repo.local", gradle.gradleUserHomeDir.resolve("caches/robolectric").path)
}
