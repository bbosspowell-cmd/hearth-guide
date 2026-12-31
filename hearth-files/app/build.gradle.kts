import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The signing key is deliberately not in the repository. See README.md.
val keys = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.hearth.files"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.hearth.files"
        minSdk = 26
        // Kept at 29 on purpose: many TVs have no "All files access" screen, and at 29 a single
        // "Allow" pop-up gives a file manager full access on every Android version.
        targetSdk = 29
        versionCode = 2
        versionName = "1.1"
    }
    signingConfigs {
        if (keys.containsKey("storeFile")) create("release") {
            storeFile = rootProject.file(keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += listOf("META-INF/**", "org/bouncycastle/**/*.properties") }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { t ->
            // Optional: a mirror for Robolectric's Android jars, and a folder for screenshots.
            listOf("robolectric.dependency.repo.url", "shots").forEach { k -> System.getProperty(k)?.let { t.systemProperty(k, it) } }
            t.maxHeapSize = "2g"; t.maxParallelForks = 2
        }
    }
    lint { abortOnError = true; disable += listOf("SetTextI18n", "HardcodedText", "GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi", "ExpiredTargetSdkVersion") }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10") { exclude(group = "javax.servlet") }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
}
