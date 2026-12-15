# Extraction Plan

Ordered phases for extracting `:container` and `:container-microg` from `vdroidwaxmoon`:

1. **Module & Build Scaffolding**:
   - Add `android-library` & coroutines entries to `gradle/libs.versions.toml`.
   - Set `SDK_GROUP` and `SDK_VERSION` in `gradle.properties`; include `:container` and `:container-microg` in `settings.gradle.kts`.
2. **Core `:container` Extraction**:
   - Move `cpp/`, `assets/`, `org.waxmoon.play.*`, and `com.ark.vdroid.waxmoon.engine.*` runtime adapters into `:container`.
   - Extract `${applicationId}`-scoped manifest components and `VdroidContainer`-prefixed proxy/splash themes.
   - Fix AAR coupling: dynamic `hostAppClassName` in `ProxyGuestCompat`, `BuildConfig.SDK_VERSION` in `EngineBootstrap.resolveAssetStamp`, configurable `PersistentLog`, and `consumer-rules.pro`.
   - Implement public Kotlin-first API (`ContainerSdk`, `Container`, `ProfileScope`, `ContainerResult`/`ContainerError`, `ContainerEvent`).
3. **Optional `:container-microg` Extraction**:
   - Implement `MicroGManager` and `MicroGFetcher` (`GitHubMicroGFetcher`) purely on `:container`'s `ProfileScope`.
   - Isolate per-profile markers to `<filesDir>/vdroid-microg/profile-<id>.flag`.
4. **`:app` Migration**:
   - Depend on `:container` and `:container-microg`; remove `externalNativeBuild`, duplicate manifest components, and old `engine/` files.
   - Update `WaxmoonApplication`, `ShellController`, and `MainActivity`.
5. **Verification Gate**:
   - `./gradlew :container:testDebugUnitTest :container-microg:testDebugUnitTest :app:testDebugUnitTest`
   - `./gradlew :container:assembleRelease :container:publishToMavenLocal :container-microg:publishToMavenLocal :app:assembleDebug`
