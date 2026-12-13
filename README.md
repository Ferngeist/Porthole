# Porthole

Porthole runs ARM64 Linux workloads on Android: persistent Alpine workspaces, and Linux services that other apps on the same phone can connect to when you allow it.

> **Status: pre-alpha.**

## What's here

- `app/`: the Android app (persistent Alpine workspaces).
- [`native/`](native/README.md): the JNI bridge to the runtime (`libappine.so`) and the Gradle tasks that build it.
- [`vendor/appine`](UPSTREAM.md): the runtime, a fork of [Appine](https://github.com/mthli/appine), as a git submodule.

## Build the native runtime

You need a Linux build host with:

- JDK 17
- Android SDK Platform 37 and Build Tools 37.0.0, with `ANDROID_HOME` set
- NDK 29.0.14206865
- Rust 1.90.0 with the `aarch64-linux-android` target, and `cargo-ndk` 4.1.2

```sh
git clone --recursive https://github.com/Ferngeist/porthole.git
cd porthole
./gradlew :native:buildPortholeAppine
```

This writes `native/build/generated/portholeAppine/jniLibs/arm64-v8a/libappine.so`.

If you cloned without `--recursive`, run `git submodule update --init` first.

## Build the app

```sh
./gradlew :app:assembleDebug
```

The first build downloads the Alpine minirootfs with `vendor/appine/scripts/fetch-rootfs`, which checks it against the SHA-256 pinned in that script, and packages it with `libappine.so`. The APK is `app/build/outputs/apk/debug/app-debug.apk`.

## License

Porthole is licensed under the [GNU Affero General Public License v3.0](LICENSE). See [UPSTREAM.md](UPSTREAM.md) for the upstream code it builds on.
