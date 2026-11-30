import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing: CI passes MOTUS_KEYSTORE_* env vars; locally, ~/.config/motus/keystore.properties.
val signing = Properties().apply {
    val f = File(System.getProperty("user.home"), ".config/motus/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
    System.getenv("MOTUS_KEYSTORE_FILE")?.let { setProperty("storeFile", it) }
    System.getenv("MOTUS_KEYSTORE_PASSWORD")?.let { setProperty("storePassword", it); setProperty("keyPassword", it) }
    System.getenv("MOTUS_KEY_ALIAS")?.let { setProperty("keyAlias", it) }
}

android {
    namespace = "net.motus.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "net.motus.app"
        minSdk = 29
        targetSdk = 34
        versionCode = providers.gradleProperty("motus.versionCode").get().toInt()
        versionName = providers.gradleProperty("motus.version").get()
    }
    signingConfigs {
        create("release") {
            if (signing.getProperty("storeFile") != null) {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (signing.getProperty("storeFile") != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
        debug { applicationIdSuffix = ".debug"; versionNameSuffix = "-debug" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/9/previous-compilation-data.bin") }
}

dependencies {
    implementation(project(":shared"))
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

dependencies { testImplementation("junit:junit:4.13.2") }

// Bundle the repo's CHANGELOG.md so the app can show "What's new".
val whatsNewDir = layout.buildDirectory.dir("generated/whatsnew")
val copyChangelog by tasks.registering(Copy::class) {
    from(rootProject.file("CHANGELOG.md"))
    into(whatsNewDir)
}
android.sourceSets["main"].assets.srcDir(whatsNewDir)
tasks.named("preBuild") { dependsOn(copyChangelog) }
