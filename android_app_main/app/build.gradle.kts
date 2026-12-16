import java.io.File
import java.security.SecureRandom
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val repoRoot: File = rootProject.projectDir.parentFile
val versionFile = File(repoRoot, "VERSION")
val appVersionName: String = if (versionFile.exists()) versionFile.readText().trim().ifEmpty { "1.1.0" } else "1.1.0"

val keystoreDir = File(rootProject.projectDir, ".signing")
val localKeystoreFile = File(keystoreDir, "easycolab_release.jks")
val keystorePropsFile = File(keystoreDir, "keystore.properties")
val ksProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun generateRandomSecret(len: Int = 24): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    val rng = SecureRandom()
    return (1..len).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")
}

val ksStorePass: String = System.getenv("EASYCOLAB_KEYSTORE_PASS")
    ?: ksProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
    ?: generateRandomSecret(24)
val ksKeyAlias: String = System.getenv("EASYCOLAB_KEY_ALIAS")
    ?: ksProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    ?: "easycolab_release"
val ksKeyPass: String = System.getenv("EASYCOLAB_KEY_PASS")
    ?: ksProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
    ?: ksStorePass

if (!localKeystoreFile.exists()) {
    keystoreDir.mkdirs()
    val javaHome = System.getProperty("java.home")
    val keytoolBin = File(javaHome, "bin/keytool").takeIf { it.exists() }?.absolutePath ?: "keytool"
    try {
        val code = ProcessBuilder(
            keytoolBin, "-genkeypair", "-v",
            "-storetype", "PKCS12",
            "-keystore", localKeystoreFile.absolutePath,
            "-alias", ksKeyAlias,
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
            "-storepass", ksStorePass, "-keypass", ksKeyPass,
            "-dname", "CN=EasyColab TV, OU=TV, O=EasyColab, L=Studio, ST=Studio, C=US"
        ).redirectErrorStream(true).start().waitFor()
        if (code == 0 && !keystorePropsFile.exists()) {
            Properties().apply {
                setProperty("storePassword", ksStorePass)
                setProperty("keyAlias", ksKeyAlias)
                setProperty("keyPassword", ksKeyPass)
            }.let { p ->
                keystorePropsFile.outputStream().use { p.store(it, "EasyColab Android Signing Key") }
                keystorePropsFile.setReadable(false, false)
                keystorePropsFile.setReadable(true, true)
            }
        }
    } catch (_: Exception) {
    }
}

android {
    namespace = "com.easycolab.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.easycolab.studio"
        minSdk = 26
        targetSdk = 35
        versionCode = 10200
        versionName = appVersionName
    }

    signingConfigs {
        create("localRelease") {
            if (localKeystoreFile.exists()) {
                storeFile = localKeystoreFile
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (localKeystoreFile.exists()) {
                signingConfigs.getByName("localRelease")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.4")
}
