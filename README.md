# Porthole

Porthole runs ARM64 Linux workloads on Android: persistent Debian workspaces, commands that can keep running, and app-owned workspaces that other apps can reach through Porthole when you allow it.

> **Status: pre-alpha.**

## What's here

- `app/`: the Android app for persistent Debian workspaces.
- `porthole-api/`: the contract version 2 workspace API.
- `exampleClient/`: the documented gateway client example using only public contract version 2.
- `portholeClient/`: the smaller standalone client used by the app's device tests.
- [`native/`](native/README.md): the JNI bridge to the runtime (`libappine.so`) and the Gradle tasks that build it.
- [`vendor/appine`](UPSTREAM.md): the runtime, a fork of [Appine](https://github.com/mthli/appine), as a git submodule.

## Upgrading

New workspaces start from Debian 13. Workspaces created from the earlier Alpine base stay on Alpine.
Upgrading keeps existing workspaces and their guest files, including saved workspace notes.
Workspace note editing has been removed, so unsaved editor drafts are discarded on upgrade.

The installed version is at the bottom of the Workspaces tab. The first time you open Porthole each
day, it asks GitHub for a newer release and shows a link if there is one.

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

The first build downloads the Debian 13 root filesystem (47.5 MB) with `scripts/fetch-seed`, which checks it against the SHA-256 pinned in that script, and packages it with `libappine.so`. The APK is `app/build/outputs/apk/debug/app-debug.apk`.

## Reach a workspace's server from outside it

Start the server as a workspace command, listening on `127.0.0.1` or `0.0.0.0`. On the workspace's
screen, enter its port under **External access** and tap **Open port**, then **Open in browser**.
Porthole serves it at `127.0.0.1` on the phone, on the same port number when that is free and
1024 or higher. Any app on the phone can connect while the port is open.

To reach it from other devices, turn on **Allow other devices** before opening the port, and use the
`http://` address Porthole shows. The phone must be on Wi-Fi or Ethernet. The connection isn't
encrypted and anyone on that network can connect, so use a server that asks for a password. Reopen
the port after the phone changes network.

Ports close when you close them, detach or delete the workspace, or Porthole's process ends.

## Connect from another Android app

An app asks Porthole for an app-owned workspace, installs and runs its gateway, connects to a
port that the gateway is listening on, reconnects after the client process exits, and stops its
command. The example client walks through the whole journey, including approval and denial,
foreground activation, persistent start, output, port communication, Stop and grant loss:

```sh
./gradlew :exampleClient:assembleDebug
```

No manual guest setup in Porthole is needed: the example runs its own install command inside its
workspace and saves the gateway as a keep-running command. Porthole's job UI offers an individual
Stop for each command; there is no Stop all action. A workspace's worker closes as soon as its
last command finishes and its last stream closes, while keep-running commands are restarted by
Porthole after exits and reboots when permissions allow.

[Client integration](docs/client-integration.md) documents the contract version 2 flow and how
to handle restricted background execution, permission recovery and revoked access. For any
client, declare the package `com.tamimarafat.porthole` under `<queries>` and request
the `com.tamimarafat.porthole.permission.CONNECT_SERVICE` permission in the manifest. Call
`requestWorkspace`, `workspace`, `run`, `read` and `stop` on the provider as defined by
[WorkspaceApi](porthole-api/src/main/java/com/tamimarafat/porthole/api/WorkspaceApi.kt), and open
`streamUri(key, port)` in `rw` mode to reach a loopback port in the workspace.

## License

Porthole is licensed under the [GNU Affero General Public License v3.0](LICENSE). See [UPSTREAM.md](UPSTREAM.md) for the upstream code it builds on.
