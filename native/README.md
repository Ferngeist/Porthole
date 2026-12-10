# native (JNI bridge to libappine.so)

## Overview
`:native` owns the bridge between Kotlin and the Appine runtime in `vendor/appine`: the Kotlin `Native*` objects and the Cargo builds of `libappine.so`. It is an Android library only so it can resolve the SDK's NDK; nothing depends on its AAR.

## Interface
- `kotlin/io/github/mthli/appine/Native*.kt`: `NativeLibrary`, `NativeStore`, `NativeBrowse`, `NativeConsole` and `NativeMachine`. They are `internal`, so an app stages them as generated Kotlin source instead of depending on this module.
- Task `buildAppine` builds with `--features test-hooks,borrow-check` into `native/build/generated/appine/jniLibs`, with `CARGO_TARGET_DIR=vendor/appine/target/android`. It is for debug and verification builds only.
- Task `buildPortholeAppine` builds without features into `native/build/generated/portholeAppine/jniLibs`, with `CARGO_TARGET_DIR=vendor/appine/target/porthole-android`. The Porthole app ships this build.
- Both run `cargo +1.90.0 ndk -t arm64-v8a --platform 30 ... build --locked -p appine-android --profile release` and set `ANDROID_NDK_HOME`/`ANDROID_NDK_ROOT` to the SDK's NDK 29.0.14206865.

## Invariants
- Consumers must use the namespace `io.github.mthli.appine`: the JNI symbols are `Java_io_github_mthli_appine_<object>_<method>` [`vendor/appine/hosts/android/src/lib.rs`].
- Consumers must enable `buildFeatures.buildConfig`, because `NativeLibrary`'s initializer reads `BuildConfig.DEBUG`.
- The two Cargo targets stay separate: cargo-ndk copies `libappine.so` after Cargo releases its lock.
- The tasks never count as up to date, so Cargo's own incremental build owns invalidation.
