plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

val sdkGroup = (project.findProperty("SDK_GROUP") as String?) ?: "com.ark.vdroid"
val sdkVersion = (project.findProperty("SDK_VERSION") as String?) ?: "0.1.0"

android {
    namespace = "com.ark.vdroid.container"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += "arm64-v8a"
        }

        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    api(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = sdkGroup
                artifactId = "container"
                version = sdkVersion
                from(components["release"])
            }
        }
    }
}
