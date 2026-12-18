plugins {
    alias(libs.plugins.android.application)
}

// Release signing is injected by CI through environment variables (GitHub Secrets);
// without them the release build falls back to the debug key for local installs.
val envKeystoreFile = providers.environmentVariable("KEYSTORE_FILE").orNull
val envStorePassword = providers.environmentVariable("KEYSTORE_PASSWORD").orNull
val envKeyAlias = providers.environmentVariable("KEY_ALIAS").orNull
val envKeyPassword = providers.environmentVariable("KEY_PASSWORD").orNull
val hasSigning = !envKeystoreFile.isNullOrBlank() && !envStorePassword.isNullOrBlank() &&
    !envKeyAlias.isNullOrBlank() && !envKeyPassword.isNullOrBlank()

android {
    namespace = "com.vvtool.vitremote"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.github.hhhmb763collab.vitremote"
        minSdk = 24
        targetSdk = 37
        versionCode = 11
        versionName = "1.1.7"
    }

    val releaseSigningConfig = if (hasSigning) {
        val ksFile = rootProject.file(envKeystoreFile!!)
        require(ksFile.isFile) { "Signing keystore not found: " + ksFile.absolutePath }
        signingConfigs.create("releaseSigning") {
            storeFile = ksFile
            storePassword = envStorePassword
            keyAlias = envKeyAlias
            keyPassword = envKeyPassword
        }
    } else {
        null
    }
    buildTypes {
        release {
            optimization {
                enable = true
            }
            signingConfig = releaseSigningConfig ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
}
