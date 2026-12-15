# vdroid Container SDK

> Embeddable Android container SDK for running isolated, multi-profile apps inside any Android app — no root required.

`vdroid` packages a full Android application virtualization runtime (`:container`) and an optional microG provisioning extension (`:container-microg`) behind a clean, Kotlin-first SDK API.

---

## Highlights

- **Embeddable AAR Library (`com.ark.vdroid:container`)** — Drop-in Android Library with zero UI/Compose dependencies and zero hardcoded network calls.
- **Multi-Profile Isolation** — Run multiple independent **Guest App** instances across isolated **Profiles** (`ProfileId(0)`, `ProfileId(1)`, …).
- **Flexible Install Sources** — Import apps already installed on the **Host** (`InstallSource.HostPackage`) or install directly from APKs (`InstallSource.ApkFile`, `InstallSource.ApkUri`).
- **Process & Authority Isolation** — Composition-based `Application` hooks (`ContainerSdk.attachBase` / `onCreate` + `isHostMainProcess`) and `${applicationId}`-scoped manifest placeholders prevent collisions across Host apps.
- **Optional microG Extension (`com.ark.vdroid:container-microg`)** — One-call microG provisioning and Play Store switching built purely on `:container`'s public API, with pluggable `MicroGFetcher`.
- **Native I/O Virtualization** — Bundled `arm64-v8a` `libvdroid_io.so` GOT hooker + encrypted runtime assets with consumer R8/ProGuard rules included.

---

## Modules

| Module | Artifact | Purpose |
| --- | --- | --- |
| **`:container`** | `com.ark.vdroid:container:0.1.0` | Core Container runtime, multi-process proxy/admin components, `vdroid_io` JNI, and public SDK |
| **`:container-microg`** | `com.ark.vdroid:container-microg:0.1.0` | Optional microG downloader, installer, and GMS/Play Store switcher |
| **`:app`** | `com.ark.vdroid` | Reference **Host** app built with Jetpack Compose |

---

## Quick Start

### 1. Add Dependencies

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
    implementation("com.ark.vdroid:container-microg:0.1.0") // optional
}
```

### 2. Hook Your Host `Application`

```kotlin
class MyHostApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        ContainerSdk.attachBase(
            app = this,
            config = ContainerConfig(
                logger = ContainerLogger.Logcat,
                gmsCompatMode = GmsCompatMode.AUTO,
            ),
        )
    }

    override fun onCreate() {
        super.onCreate()
        ContainerSdk.onCreate(this)
        if (!ContainerSdk.isHostMainProcess(this)) return

        // Host-only setup (Hilt/Koin, Room, WorkManager, Crashlytics...)
    }
}
```

### 3. Install & Launch a Guest App

```kotlin
val container = ContainerSdk.container(context)
val profile = container.profile(ProfileId.DEFAULT)

profile.install(InstallSource.HostPackage("com.example.app"))
    .onSuccess { guest ->
        profile.launch(guest.packageName)
    }
    .onFailure { error ->
        Log.e("Host", "Container error: ${error.message}")
    }
```

### 4. Optional microG Setup

```kotlin
val microG = container.profile(ProfileId.DEFAULT).microG(context)
if (microG.status().getOrNull()?.isMicroG != true) {
    microG.install { progress ->
        Log.d("microG", progress.message)
    }
}
```

---

## Build, Test & Publish Locally

```sh
# Run unit tests across all modules
./gradlew :container:testDebugUnitTest :container-microg:testDebugUnitTest :app:testDebugUnitTest

# Build release AARs and publish to mavenLocal()
./gradlew :container:assembleRelease :container:publishToMavenLocal :container-microg:publishToMavenLocal

# Build and install the reference Host app
./gradlew :app:assembleDebug :app:installDebug
```

---

## Documentation

- [SDK Architecture](docs/sdk-architecture.md) — Module boundaries, internal seams, and multi-process lifecycle
- [SDK API Reference](docs/sdk-api-reference.md) — Complete API reference for `:container` and `:container-microg`
- [Host Integration Guide](docs/host-integration-guide.md) — Gradle, permissions, R8, ABI, and microG integration steps
- [Extraction Plan](docs/extraction-plan.md) — Module extraction phases and verification gate
- [Glossary](GLOSSARY.md) — Canonical domain terms (`Host`, `Container`, `Guest App`, `Profile`)
