# Upstream dependencies

`vendor/appine` is a git submodule pinned to the `porthole` branch of [Ferngeist/appine](https://github.com/Ferngeist/appine/tree/porthole), a fork of [Appine](https://github.com/mthli/appine/tree/0e8b2b24387e494227f85f69553fb683f5f9b882) at `0e8b2b24387e494227f85f69553fb683f5f9b882` (four commits after `v1.3.0-5`). Appine is licensed under AGPL-3.0-or-later. The Kotlin JNI objects in `native/kotlin` and the Gradle wrapper come from Appine `v1.0.1-2` (`3a7019ebfa23dc45a28a9862b0a2d1b28c6e264e`); the fork keeps its JNI exports compatible with them.

The fork's commits on top of that revision record every local change:

- removes the upstream Android app, website, CI, the VT bridge with its Ghostty, Wuffs, and Zig build dependencies, and the GPU (virglrenderer) build;
- adds a `--minirootfs-only` option to `scripts/fetch-rootfs`, which skips package downloads and keeps the rootfs verification;
- adds the workspace file broker (extended to forward the 1.3 inode store API to the isolated worker), service bridge, machine module, workspace and service job entry points, and the syscall changes they need;
- renames the runtime's Porthole-specific names and documents Porthole's build paths.

The fetch script verifies `alpine-minirootfs-3.24.3-aarch64.tar.gz` against its pinned SHA-256 digest `4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50`. The rootfs contains packages with individual licenses recorded in its APK package database.
