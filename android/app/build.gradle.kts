import java.util.Properties

plugins {
    id("com.android.application")
}

// The release key lives outside the repo. Point HOMEBOARD_SIGNING at a properties file
// (storeFile, storePassword, keyAlias, keyPassword) or use the default path below.
// Without the file the release build stays unsigned.
val signingFile = File(
    System.getenv("HOMEBOARD_SIGNING")
        ?: File(System.getProperty("user.home"), ".config/home-board/signing.properties").path,
)
val signingProps = Properties().apply {
    if (signingFile.isFile) signingFile.inputStream().use { load(it) }
}
val canSign = signingFile.isFile && listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all {
    !signingProps.getProperty(it).isNullOrBlank()
}

android {
    namespace = "io.github.janhorak58.homeboard"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.janhorak58.homeboard"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        if (canSign) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (canSign) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
        // Cosmetic checks that do not matter for a few small layouts.
        disable += listOf("NestedWeights", "UseCompoundDrawables", "Overdraw", "PluralsCandidate", "RtlSymmetry", "GradleDependency", "OldTargetApi")
    }
}

// Run the unit tests for the release variant too (testReleaseUnitTest).
androidComponents {
    beforeVariants { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}

dependencies {
    // Test only. The Android stubs of org.json do nothing on the JVM.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
