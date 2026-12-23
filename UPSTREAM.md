# Upstream dependencies

`vendor/appine` is a git submodule pinned to the `porthole` branch of [Ferngeist/appine](https://github.com/Ferngeist/appine/tree/porthole), a fork of [Appine](https://github.com/mthli/appine/tree/db6f52ca66587287f5b4a8ee47b512ed0a372f97) at `db6f52ca66587287f5b4a8ee47b512ed0a372f97` (122 commits after `v1.4.0-6`). Appine is licensed under AGPL-3.0-or-later. The Kotlin JNI objects in `native/kotlin` and the Gradle wrapper come from Appine `v1.0.1-2` (`3a7019ebfa23dc45a28a9862b0a2d1b28c6e264e`); the fork keeps its JNI exports compatible with them. The fork's history before it was rebased onto that revision, based on `0e8b2b24387e494227f85f69553fb683f5f9b882`, stays on its `porthole-pre-upstream-rebase` branch so that older Porthole commits still resolve their submodule.

The fork's commits on top of that revision record every local change:

- removes the upstream Android app, website, CI, the VT bridge with its Ghostty, Wuffs, and Zig build dependencies, the GPU (virglrenderer) build, and the audio, display (Wayland, GLES) and X11 features;
- adds a `--minirootfs-only` option to `scripts/fetch-rootfs`, which skips package downloads and keeps the rootfs verification;
- adds the workspace file broker (extended to forward the inode store API to the isolated worker, and to keep a translation cache for each workspace), service bridge, machine module, workspace and service job entry points, and the syscall changes they need;
- gives workspace machines a brokered host network with a network-off op, refuses non-global host dials, and runs workspace commands as guest root;
- renames the runtime's Porthole-specific names and documents Porthole's build paths.

## Debian guest base

New workspaces start from the unmodified Debian 13.7 arm64 root filesystem built by [debuerreotype](https://github.com/debuerreotype/docker-debian-artifacts), pinned by commit and SHA-256 in `scripts/fetch-seed` and shipped in the APK. Its packages keep their individual licenses, recorded in the archive under `usr/share/doc`; the build lists every package with its source version in `assets/notices/debian.txt`.
