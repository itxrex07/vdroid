plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

val sdkGroup = (project.findProperty("SDK_GROUP") as String?) ?: "com.ark.vdroid"
val sdkVersion = (project.findProperty("SDK_VERSION") as String?) ?: "0.1.0"

android {
    namespace = "com.ark.vdroid.container.microg"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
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
    api(project(":container"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = sdkGroup
                artifactId = "container-microg"
                version = sdkVersion
                from(components["release"])
            }
        }
    }
}
