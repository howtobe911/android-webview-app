plugins {
    id("com.android.application")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.second.risedie.challengeapp"
    compileSdk = 36

    // Signing material must live outside the repository. CI environment variables
    // take precedence; local/release automation may use external Gradle properties.
    val releaseKeystorePath = System.getenv("CM_KEYSTORE_PATH")
        ?: providers.gradleProperty("GRAFIT_KEYSTORE_PATH").orNull
    val releaseKeystorePassword = System.getenv("CM_KEYSTORE_PASSWORD")
        ?: providers.gradleProperty("GRAFIT_KEYSTORE_PASSWORD").orNull
    val releaseKeyAlias = System.getenv("CM_KEY_ALIAS")
        ?: providers.gradleProperty("GRAFIT_KEY_ALIAS").orNull
    val releaseKeyPassword = System.getenv("CM_KEY_PASSWORD")
        ?: providers.gradleProperty("GRAFIT_KEY_PASSWORD").orNull
    val releaseSigningConfigured = listOf(
        releaseKeystorePath,
        releaseKeystorePassword,
        releaseKeyAlias,
        releaseKeyPassword,
    ).all { !it.isNullOrBlank() }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(requireNotNull(releaseKeystorePath))
                storePassword = requireNotNull(releaseKeystorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    defaultConfig {
        applicationId = "com.second.risedie.challengeapp"
        minSdk = 28
        targetSdk = 36

        // Release identity is source-controlled. Bump these Gradle properties explicitly for a new release.
        versionCode = providers.gradleProperty("GRAFIT_VERSION_CODE").get().toInt()
        versionName = providers.gradleProperty("GRAFIT_VERSION_NAME").get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        vectorDrawables {
            useSupportLibrary = true
        }

        val billingChannel = providers.gradleProperty("GRAFIT_DISTRIBUTION_CHANNEL").orElse("disabled").get()
        require(billingChannel in setOf("disabled", "direct", "play")) { "Invalid GRAFIT_DISTRIBUTION_CHANNEL" }
        buildConfigField("boolean", "GRAFIT_TELEMETRY_ENABLED", providers.gradleProperty("GRAFIT_TELEMETRY_ENABLED").orElse("false").get().toBoolean().toString())
        buildConfigField("String", "BILLING_CHANNEL", "\"$billingChannel\"")
        buildConfigField("String", "APP_WEB_URL", "\"https://second.risedie.ru/web\"")
        buildConfigField(
            "String",
            "APP_ALLOWED_HOSTS_JSON",
            "\"[\\\"second.risedie.ru\\\",\\\"www.second.risedie.ru\\\"]\""
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

        // Dedicated installable target for on-device instrumentation. The ordinary
        // debug variant stays disabled so release/deployment behavior is unchanged.
        create("instrumentation") {
            initWith(getByName("release"))
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    testBuildType = "instrumentation"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}


androidComponents {
    beforeVariants(selector().withBuildType("debug")) { variantBuilder ->
        variantBuilder.enable = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.play:integrity:1.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.health.connect:connect-client:1.1.0-rc03")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")
    testImplementation("junit:junit:4.13.2")
    // Local JVM origin tests need a JSON implementation, not android.jar's throwing stubs.
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
