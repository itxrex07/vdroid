# Host Integration Guide

Step-by-step instructions for integrating **vdroid Container SDK** into any Android **Host** application.

## 1. Gradle Setup

Add `:container` (and optionally `:container-microg`) to your app module's `build.gradle.kts`, and restrict native ABIs to `arm64-v8a` (required by `libvdroid_io.so` in v1):

```kotlin
android {
    defaultConfig {
        minSdk = 24
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
}

dependencies {
    implementation("com.ark.vdroid:container:0.1.0")
    // Optional: microG provisioning & GMS switching
    implementation("com.ark.vdroid:container-microg:0.1.0")
}
```

> **Note on reserved asset names**: `:container` bundles `core-crypt`, `engine-crypt`, `ext-crypt`, `dic`, and `mnc.enc` at the root of `assets/`. Avoid placing files with these exact names in your Host `assets/` directory.

## 2. Hook `Application` Lifecycle

In your **Host** `Application` class, attach the SDK in `attachBaseContext` and guard Host-only initialization in `onCreate` with `ContainerSdk.isHostMainProcess(this)`:

```kotlin
class MyHostApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        ContainerSdk.attachBase(
            app = this,
            config = ContainerConfig(
                logger = ContainerLogger.Logcat, // or ContainerLogger.File(maxRetentionHours = 24)
                installCrashHandler = false,
                gmsCompatMode = GmsCompatMode.AUTO,
            ),
        )
    }

    override fun onCreate() {
        super.onCreate()
        ContainerSdk.onCreate(this)
        if (!ContainerSdk.isHostMainProcess(this)) return

        // Safe to initialize Host DI (Hilt/Koin), Room, WorkManager, Crashlytics, etc. here.
    }
}
```

## 3. Install & Launch a Guest App

```kotlin
val container = ContainerSdk.container(context)
val profile = container.profile(ProfileId.DEFAULT)

// Import an app from the Host device or install an APK file
profile.install(InstallSource.HostPackage("com.example.guest"))
    .onSuccess { guest ->
        profile.launch(guest.packageName)
    }
    .onFailure { error ->
        Log.e("Host", "Failed: ${error.message}")
    }
```

Use different `ProfileId` values (e.g., `ProfileId(1)`) for isolated multi-instance spaces.

## 4. Permissions & Manifest Merging

`:container` automatically merges its `:admin`, `:analyze.p0..p19`, and `:proxy.p0..p49` components using `${applicationId}` placeholders so multiple Host apps never collide on the same device.

`:container` declares only core permissions (`INTERNET`, `QUERY_ALL_PACKAGES`, `FOREGROUND_SERVICE`, `WAKE_LOCK`). If your **Guest Apps** require additional capabilities (e.g., `CAMERA`, `RECORD_AUDIO`, `ACCESS_FINE_LOCATION`, `READ_CONTACTS`, `POST_NOTIFICATIONS`, `READ_MEDIA_*`), declare those `<uses-permission>` entries in your Host `AndroidManifest.xml` and request runtime permissions in your Host UI as needed.

## 5. Optional microG Setup

```kotlin
val microG = container.profile().microG(context)
val status = microG.status().getOrNull()
if (status?.isMicroG != true) {
    microG.install { progress ->
        Log.d("microG", progress.message)
    }
}
```
