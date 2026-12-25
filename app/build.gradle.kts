import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
}

// Public releases use GitHub. Other update sites require explicit build settings.
val releasePropsFile = System.getenv("CHRIS_PROXY_RELEASE_PROPERTIES")
    ?.takeIf { it.isNotBlank() }?.let { file(it) }
val releaseProps = Properties().apply {
    releasePropsFile?.takeIf { it.isFile }?.reader(Charsets.UTF_8)?.use { load(it) }
}
val releaseUpdateUrl = System.getenv("CHRIS_PROXY_UPDATE_URL")?.trim().orEmpty()
val mirrorRoot = System.getenv("CHRIS_PROXY_MIRROR_ROOT")?.trim().orEmpty()
val devPassword = System.getenv("CHRIS_PROXY_DEV_PASSWORD")
fun quotedUpdateUrl(value: String) =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "hk.chris.proxy"
    compileSdk = 36

    defaultConfig {
        applicationId = "hk.chris.proxy"
        minSdk = 26
        targetSdk = 36
        buildConfigField("String", "UPDATE_MIRROR_ROOT", quotedUpdateUrl(mirrorRoot))
        versionCode = 31
        versionName = "1.5.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Target device is GrapheneOS on Pixel/ARM64. Avoid shipping
            // three unused native ABIs and inflating the APK to 300+ MB.
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("projectDebug") {
            storeFile = file("keys/chrisproxy-dev.keystore")
            storePassword = devPassword
            keyAlias = "chrisproxy-dev"
            keyPassword = devPassword
        }
        if (releasePropsFile?.isFile == true) {
            create("release") {
                storeFile = file(releaseProps.getProperty("storeFile"))
                storePassword = releaseProps.getProperty("storePassword")
                keyAlias = releaseProps.getProperty("keyAlias")
                keyPassword = releaseProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("String", "DEFAULT_UPDATE_URL", quotedUpdateUrl(releaseUpdateUrl))
            // A project-local debug key is generated in keys/ and is never read
            // from the user's shared ~/.android/debug.keystore.
            signingConfig = signingConfigs.getByName("projectDebug")
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            buildConfigField("String", "DEFAULT_UPDATE_URL", quotedUpdateUrl(releaseUpdateUrl))
            // libbox is gomobile JNI; shrinking would need exhaustive keep
            // rules and buys little next to the native library size.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    packaging {
        // Compress the native core for downloads. Android extracts it at install time.
        jniLibs.useLegacyPackaging = true
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

// Check the certificate on APK and bundle packaging, including aggregate builds.
val verifyReleaseIdentity = tasks.register("verifyReleaseIdentity") {
    doLast {
        check(releasePropsFile?.isFile == true) { "缺少正式簽章設定，無法封裝 Release" }
        val store = KeyStore.getInstance(file(releaseProps.getProperty("storeFile")),
            releaseProps.getProperty("storePassword").toCharArray())
        val certificate = requireNotNull(store.getCertificate(releaseProps.getProperty("keyAlias"))) {
            "找不到正式簽章憑證"
        }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        val expected = releaseProps.getProperty("certificateSha256")
            ?: System.getenv("CHRIS_PROXY_SIGNER_SHA256").orEmpty()
        check(fingerprint.equals(expected.trim().replace(":", ""), ignoreCase = true)) {
            "請檢查正式憑證及 certificateSha256 指紋"
        }
    }
}
tasks.matching { it.name in setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle") }
    .configureEach { dependsOn(verifyReleaseIdentity) }

// Some AndroidX transitive deps still pull the pre-1.8 kotlin-stdlib-jdk7/jdk8
// jars, which duplicate classes now inside kotlin-stdlib (same fix as the ERP app).
configurations.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity:1.9.3")
    implementation("com.google.android.material:material:1.12.0")
    // Export gate: per-use Keystore signature behind BiometricPrompt (same as Chris Secure).
    implementation("androidx.biometric:biometric:1.1.0")
    // In-app QR scanning and QR generation (same scanner as the ERP app).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // sing-box libbox supplies the actual TUN/protocol data plane.
    implementation("com.github.singbox-android:libbox:1.14.0")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM tests; android.jar only ships stubs.
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    // Espresso still requests Hamcrest 1.3; pin the cached, API-compatible 2.2
    // artifact so offline/reproducible builds do not fetch the legacy jar.
    androidTestImplementation("org.hamcrest:hamcrest-library:2.2")
}
