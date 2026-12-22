# Guest distribution for new workspaces

Research for `porthole-4iu` (release gate 1 in
[workspace-management.md](workspace-management.md)). Evaluates replacing the Alpine
minirootfs seed with a pinned Debian stable ARM64 rootfs for **new** workspaces. No
production code or default changed in this research.

State examined: Porthole `9059a3a` (`main`) and the `vendor/appine` fork at `6fe9f968`.
Upstream Appine's earlier Debian work is reachable in the fork history from
`fabeedc9` (the commit `UPSTREAM.md` names as the fork point), before `9ad5e6d6`
removed upstream's Android app and design rounds.

## Decision

On 2026-12-21 the user chose Debian 13.7 for new workspaces in v0.1, bundled in the APK. Existing
Alpine workspaces stay as they are. `scripts/fetch-seed` pins the seed. The rest of this document is
the research as it stood before the switch.

## Recommendation

**Adopt Debian 13 (trixie) for new workspaces**, pinned to the Debian 13.7
debuerreotype rootfs below, conditional on two device checks passing:
`apt-get install` with maintainer scripts in a **brokered** workspace, and the size
budget of shipping a ~47.5 MB seed asset (or downloading it once on first
provisioning). Keep Alpine only for existing stores; do not convert stores in place
or expose a user-facing distribution selector.

The decisive difference is glibc compatibility for client-managed gateways: official
Node.js builds, npm packages with prebuilt glibc addons, Python manylinux wheels,
and prebuilt gateway binaries work without musl rebuilds. Appine's runtime already
supports glibc/Debian and the upstream fork history records 13/13 Debian/Ubuntu
survey suites passing on arm64, including `apt` installing 571 packages. The cost is
large: 47.5 MB vs 3.8 MB compressed, ~138 MiB vs ~3.9 MiB installed, ~7× more files,
and ~7× slower host import. That cost is acceptable for a client gateway product only
if the APK/download budget and brokered `dpkg` behaviour are confirmed on a device.

If the 47.5 MB asset is not acceptable, the smaller Debian `trixie-slim` rootfs
(13.8, 30.3 MB compressed, 104 MiB unpacked, 3269 tar entries, from the same
debuerreotype project) is a viable repack option, but it is a newer pin than the one
already probed upstream and must be re-validated.

## How the Alpine seed is built and staged today

1. `vendor/appine/scripts/fetch-rootfs` pins Alpine `3.24.3`
   (`alpine-minirootfs-3.24.3-aarch64.tar.gz`, SHA-256
   `4d3f80af...f97551f50`), checks the optional Alpine release signature, verifies
   the digest, and downloads the minirootfs. Porthole passes `--minirootfs-only`, so
   the bundled `doas`/`bash`/`procps`/`bubblewrap`/`openrc` APKs are not fetched.
2. `app/build.gradle.kts:13-37,86-131`: `seedVersion` is parsed from the
   `version=` line in `fetch-rootfs`; `BuildConfig.GUEST_BASE` becomes
   `alpine-3.24.3-appine-1`. `FetchAlpineSeed` runs `fetch-rootfs --minirootfs-only`,
   and `stagePortholeAssets` stages the resulting file as the APK asset `rootfs.tgz`
   alongside `vendor/appine/android/app/src/main/assets/notices/`.
3. `app/src/main/java/io/github/mthli/appine/LocalWorkspace.kt:44-64`: creating or
   opening a missing workspace copies `assets/rootfs.tgz` to a cache file, calls
   `NativeStore.importRootfs(staging, seed)`, syncs the staging store, renames it to
   `noBackupFilesDir/workspaces/<name>`, and fsyncs the parent directory. Nothing
   distribution-specific is written after import today; for Alpine the kernel fills
   in a missing `/etc/resolv.conf` at machine start (`vfs/mod.rs:5569-5605`,
   `boot_mount_points`). The Alpine minirootfs has no `resolv.conf` but does have
   `/etc/hosts` and `/etc/inittab`.
4. `README.md:44` and `UPSTREAM.md:13` document the Alpine minirootfs, and the APK
   ships Alpine's package notices (`android/app/src/main/assets/notices/alpine.html`,
   `index.json`).

Reference Alpine seed measured from the pinned tarball: 4,029,999 bytes compressed
(3.84 MiB); 16 packages, 4,044,670 bytes installed size (3.86 MiB); imported store
8.8 MiB on disk (8,758,826 bytes apparent), 83 files / 96 dirs / 335 symlinks;
host import 0.066–0.091 s across three runs on x86_64.

## Debian seed candidate and reproducible preparation

The pinned rootfs previously probed by upstream Appine is the debuerreotype
`debian:trixie` rootfs (`fabeedc9:android/app/src/main/java/io/github/mthli/appine/Rootfs.kt:82-107`):

- URL: `https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/e36653f9967231373aeba7cff2102fd004ac4f4a/trixie/oci/blobs/rootfs.tar.gz`
  (the linear `dist-arm64v8`/trixie artifact from the official Debian Docker image
  build project, https://github.com/debuerreotype/debuerreotype).
- Size: 49,776,179 bytes (47.47 MiB).
- SHA-256: `dfb68c024d5cdf4872bb7f0be8d63874aa6d0b7a0050f1b06169573e34ea543a`.
- Contents: Debian 13.7, 78 packages, installed size 141,472 KiB (138.2 MiB), aarch64
  (`/bin`, `/lib`, `/sbin` are usrmerge symlinks to `usr/*`; `/bin/sh` resolves
  through `usr/bin/sh -> dash`). Base packages include `apt` 3.0.3, `dpkg` 1.22.22,
  `debconf`, `bash`, `dash`, `coreutils`, `debian-archive-keyring`, `_apt` user (uid
  42), `/etc/nsswitch.conf`, `/usr/sbin/policy-rc.d` (exit 101). It does **not**
  include `curl`, `wget`, `ca-certificates`, `busybox`, `ps`, `ip`, `node`, or
  `python3`; it has `/usr/bin/env` and `/usr/bin/setsid`.

I downloaded that exact URL in this research and verified the SHA-256 above.

Reproducible acquisition and import (same steps used in this evaluation):

```sh
# Fetch and verify the pinned rootfs
curl -fsSL -o debian-rootfs.tar.gz \
  https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/e36653f9967231373aeba7cff2102fd004ac4f4a/trixie/oci/blobs/rootfs.tar.gz
echo "dfb68c024d5cdf4872bb7f0be8d63874aa6d0b7a0050f1b06169573e34ea543a  debian-rootfs.tar.gz" | sha256sum -c -

# Import exactly as LocalWorkspace.importSeed does (host front end)
vendor/appine/target/release/appine-run --rootfs /tmp/store --import debian-rootfs.tar.gz
```

Seed configuration that must be applied after import (or baked into a derived,
separately pinned tarball) before a Debian store is usable like the Alpine one:

- `/etc/resolv.conf`: replace the seed's `nameserver 1.1.1.1/1.0.0.1` with
  `nameserver 127.0.0.53`. The kernel only writes the DNS stub when `resolv.conf`
  is absent (`vfs/mod.rs:5600-5605`), and the stub is what routes DNS through
  Android's `DnsResolver` (Private DNS/VPN policy). Leaving `1.1.1.1` bypasses that
  and would be dialed as an ordinary global UDP socket.
- `/etc/hosts` (absent in the seed): `127.0.0.1 localhost`, `::1 localhost
  ip6-localhost ip6-loopback`; `/etc/hostname`: `localhost` (seed has
  `debuerreotype`).
- `/usr/sbin/policy-rc.d` is already present and returns 101, preventing package
  postinst scripts from starting daemons; this should be kept because Porthole
  supervises commands itself and there is no init.
- `/etc/apt/sources.list.d/debian.sources` is deb822, `http://deb.debian.org/debian`
  + `debian-security`, suites `trixie`, `trixie-updates`, `trixie-security`,
  component `main`, signed by the bundled `debian-archive-keyring.pgp`. The seed has
  no CA certificates, so keep HTTP for apt (packages are signed) until
  `ca-certificates` is installed. Porthole's network policy is internet-only, so
  mirror presets must be public internet hosts, not a LAN mirror.
- No `/etc/inittab`, systemd, sysvinit-core or OpenRC is required: Porthole never
  calls `NativeMachine.boot`, and `Machine::boot` is a no-op without an inittab.
  Upstream Appine's Debian setup did not add one.

Measured on x86_64 host (import only; guest execution is not possible here, see
below): 0.510–0.566 s import, 4,407 files / 741 dirs / 293 symlinks / 1 hard link,
imported store 150,104 KiB on disk (142,608,544 bytes apparent). Debian seed
directory was 146 MiB extracted, including 32 MiB `/usr/share/locale`, 7.7 MiB docs,
4.2 MiB man; trimming those is where a smaller seed would come from.

## Runtime behaviour under Appine

### Host feasibility (x86_64)

I built `appine-run` from `vendor/appine` at `6fe9f968` on this x86_64 host and
attempted both tiers against imported Alpine and Debian stores:

- `--tier 1` (the production tier) exits 126: `the selected tier is not supported on
  this host`. Tier 1 is an aarch64 pass-through translator compiled only for
  aarch64 Linux/Android hosts (`core/engine/src/c/README.md`; `hosts/cli/README.md`).
- `--tier 0` starts loading the ELF but dies on the first SIMD instruction in the
  dynamic loader: Alpine `ld-musl` at pc `0x6c8d99460c30` with undefined `0x3dc3541f`;
  Debian `ld-linux` at pc `0x6aaf16617070` with undefined `0x4f00041f`. Tier 0's
  interpreter is a whitelist that delegates SIMD&FP computation to native stubs, and
  those stubs are compiled only on aarch64 hosts (`core/engine/src/c/native.c` in
  `README` terms; `NATIVE_SUPPORTED`). So a real distro guest cannot be run with
  `appine-run` on x86_64; only import/store measurements were done here.
- Cross-building an aarch64-musl `appine-run` to run under `qemu-aarch64` failed at
  `libsqlite3-sys` for lack of `aarch64-linux-musl-gcc`; not pursued.

Guest-behaviour evidence below therefore comes from the fork's upstream history
(aarch64 Linux Tier 1) and Android emulator runs recorded in the fork, not from a
guest run in this session.

### Syscall coverage for glibc, dpkg and apt

The syscall dispatcher is `core/kernel/src/syscall/mod.rs` (`dispatch`, fork commit
`6fe9f968`). It implements the Linux 6.12 arm64 surface glibc, apt and dpkg rely on:
`openat`/`openat2` (437), `statx` (291), `fchmodat2` (452), `clone3` (435),
`close_range` (436), `renameat2` (276), `copy_file_range` (285), `epoll_pwait2`
(441), `futex`/`futex_waitv` (449), `getrandom` (278), `memfd_create` (279),
`mseal` (462), `pidfd_*`, socket/sendmsg/recvmsg, and the usual process/cred/signal
calls. There is a `fast` path for cached stat/clock/futex.

Numbers that are **not** implemented and return `-ENOSYS` (recorded in `stub::hit`):
`235` (`mbind`), `293` (`rseq`), `425` (`io_uring_setup`), `444`
(`landlock_create_ruleset`). These match the five ENOSYS gaps reported by upstream's
glibc probe (`fabeedc9:docs/rounds/69-glibc-probe.md`; `452`/`fchmodat2` has since
been implemented). They are probes/optional features with fallbacks: glibc registers
`rseq` per thread and proceeds without it; libuv probes io_uring; xz probes landlock;
OpenBLAS probes NUMA via `mbind`. Debian's glibc 2.41, apt 3.0 and dpkg 1.22 worked
with them absent on the upstream aarch64 Tier 1 host.

### Package-manager and glibc evidence in fork history

- Round 69 (`10ee68cd`, file at `fabeedc9:docs/rounds/69-glibc-probe.md`): imported
  `debian:trixie` and `ubuntu:24.04` rootfs directly as stores with `appine-run` on
  an aarch64 Tier 1 host. Debian 13's apt 3.0 installed 571 packages including
  OpenJDK postinst running Java; gcc 14/g++/gdb/strace, Python 3.13 pip installing
  manylinux `numpy`/`pandas`, Debian node 20 + npm `sharp` (prebuilt glibc libvips),
  official nodejs.org glibc v24 build, rustup glibc toolchain, code-server, and
  Ubuntu 24.04 all ran. The kernel layer needed no changes. Two non-Appine issues:
  Docker-exported rootfs had empty `resolv.conf`/`hosts`, which the importer had to
  write; chroot into another distro fails without mount support (not relevant to a
  whole-store rootfs).
- Commit `f3e3165b` (and `bf58b501`): 13/13 Stage-4 glibc survey suites passed on
  arm64 Linux at `38e09d8a`: `debian-{c,java,py,node,rust,sshd,code,conda,delve,lldb,valgrind,chromium}`
  plus `ubuntu26-tools`, 0 internal errors. `debian-node.sh` covers Debian node,
  npm prebuilt `sharp`, official node v24, worker threads and npm.
- Round 99 (`fabeedc9:docs/rounds/99-choose-rootfs.md`): on Android emulators
  (Pixel 4a API 34 and API 37 16K), upstream downloaded the Debian rootfs, imported
  it, logged in via bash, and ran `apt-get update` after fixing DNS stub `FIONREAD`;
  `apt-get update` silently succeeds even on failure, so the test was tightened to
  inspect output. Upstream's `downloadedDistributionsRun` was then run with network
  on; it did not exercise `apt-get install` in the Android app.
- Round 103 (`fabeedc9:docs/rounds/103-ai-cli-survey.md`): AI CLI survey on Alpine
  3.24 vs Debian 13 included GitHub Copilot CLI, which fails on Alpine (native
  module, also on native Alpine) and works on Debian. Round 149 records Ubuntu 26.04
  (glibc 2.43) survey and `openat2`/termios2 fixes.
- Current fork still supports Debian on backup/import validation:
  `core/kernel/src/vfs/export.rs` detects `/etc/alpine-release` or
  `/etc/debian_version` (`BackupDistro::Debian`), and `core/kernel/src/inittab.rs`
  has a sysvinit Debian fixture (not used by Porthole since it never boots inittab).

### The broker gap that still needs a device

All the glibc surveys above used **host-directory stores** through `appine-run`.
Porthole workspaces do not: `AppineWorkerMachine.init` calls
`WorkspaceNative.start`, which calls `Machine::start_brokered` with the store served
over Binder by the host (`hosts/android/src/lib.rs:1294-1306`, `vfs/broker.rs`).
The broker is the isolation boundary and has its own file-operation path.

`porthole-7i1` is exactly such a brokered-store package-script failure: `apk add`
of OpenRC packages printed `fchdir: Bad file descriptor` and `ERROR:
lib/apk/exec/<pkg>.post-install: exited with error 127` for post-install and trigger
scripts during the `porthole-7sh.2` spike. The `fchdir` syscall implementation itself
returns `EBADF` only when `fd` is not open (`syscall/fs.rs:8166`), so this is likely
apk-tools' script/exec setup interacting with the workspace fd/store path, not a
missing syscall. Debian's `dpkg` runs maintainer scripts through `/bin/sh` (dash) and
does not use apk's script runner, and apt 3.0 installed 571 packages on the
non-brokered aarch64 host; nevertheless **apt/dpkg maintainer scripts in a brokered
workspace are unverified and are the first device check**.

Also relevant to gateways: a client `run` with the optional `env` extra is wrapped by
`WorkspaceCommandEnv` as `/bin/busybox env` (`WorkspaceCommandEnv.kt:14`). Debian
has no `busybox`; `/usr/bin/env` exists in both seeds. Any client passing `ENV` to
`run` would fail with `ENOENT` on Debian until this helper is changed (or the wrapper
is made distribution-neutral). Similarly `MachineCommands.diagnose` runs
`/bin/busybox sh`, and `DIAGNOSE_SCRIPT` checks `/etc/alpine-release`
(`MachineCommands.kt:15,147`); the release design removes that dedicated Alpine check
(`porthole-smc.2`), but until then it cannot run against a Debian store.

## Comparison

| Criterion | Alpine 3.24.3 minirootfs | Debian 13.7 rootfs (debuerreotype pin) |
| --- | --- | --- |
| Tarball size | 4,029,999 B (3.84 MiB) | 49,776,179 B (47.47 MiB) |
| Imported store (host x86_64) | 8.8 MiB on disk, 8.76 MB apparent | 150,104 KiB on disk, 142.6 MB apparent |
| Installed contents | 16 pkgs, 3.86 MiB installed; 83 files/96 dirs/335 symlinks | 78 pkgs, 138.2 MiB installed; 4,407 files/741 dirs/293 symlinks |
| Import time (host x86_64, 3 runs) | 0.066–0.091 s | 0.510–0.566 s |
| libc / runtime | musl 1.2.6; busybox | glibc 2.41; dash/bash/coreutils |
| Package manager | apk 3.0.8 (musl) | apt 3.0.3 + dpkg 1.22.22 (glibc) |
| Syscall needs | all present in kernel | all present except 4 optional ENOSYS probes; `fchmodat2` present |
| Upstream probes on arm64 | many musl workloads | Debian/Ubuntu 13/13 glibc surveys; apt installed 571 pkgs; Debian node + sharp + official Node v24 |
| APK impact | current asset | ~+43.6 MiB asset (if bundled) or 47.5 MB first-use download |
| Existing-store compatibility | unchanged | same inode store; old Alpine stores untouched; backup validation supports both |
| Ops/init assumptions | OpenRC packages optional; Porthole never boots | no systemd/init; policy-rc.d blocks daemon starts; Porthole supervises directly |
| Known guest issues | porthole-7i1 (`apk` post-install fchdir EBADF in brokered store) | no brokered apt/dpkg device result yet; same loopback wildcard bug porthole-p3t applies |

### Memory

No device memory measurement was possible here. What can be said from evidence:

- The runtime memory limit is Appine's anonymous-memory/OOM accounting, shared across
  machines by `MemoryPool`; guest page cache and Tier 1 translation cache add to the
  process footprint. Debian's binaries are larger (glibc `libc.so.6` ~1.7 MB,
  `bash` ~1.4 MB, `libapt-pkg` ~2.4 MB; Alpine busybox ~0.9 MB + musl ~0.7 MB), and
  the base store is ~16× larger, so expect higher cold-start translation cost, page
  cache and storage, not necessarily much higher steady-state anonymous memory.
- The `porthole-7sh.2` emulator spike recorded ~117–119 MiB machine memory in every
  OpenRC mode, identical to direct spawn; that measured Alpine + OpenRC, not a
  gateway.
- Gateway steady-state memory will be dominated by the gateway runtime (e.g. Node),
  not the seed. Measure on the same device/workload before release; upstream's
  103-ai-CLI survey shows Tier 1 translation overhead is workload-sensitive.

## Existing stores and upgrade implications

- Stores are distribution-agnostic inode stores (`noBackupFilesDir/workspaces/<name>`).
  Seed change affects only imports for new/missing stores in `LocalWorkspace`.
  Existing Alpine stores, their guest files, owner records, network settings, job
  history and saved keep-running commands remain as they are; no in-place conversion.
- Rollout of a Debian default would require, before shipping:
  1. A new pinned fetch/verify task or updated `fetch-rootfs` manifest, and
     `GUEST_BASE`/`seedVersion` update in `app/build.gradle.kts` (currently derives
     `alpine-<version>-appine-1`).
  2. Post-import configuration (resolv.conf stub, hosts, hostname) in
     `LocalWorkspace.importSeed` or a derived, pinned tarball; otherwise DNS bypasses
     Android's resolver on Debian.
  3. Replace `/bin/busybox` assumptions: `WorkspaceCommandEnv` wrapper (use
     `/usr/bin/env`), any remaining fixed `/bin/busybox sh` diagnostics/commands, and
     device tests that invoke `busybox nc`/`setsid`/`apk`/Alpine CDN. Debian's base
     has no `nc`/`busybox`; tests or clients must install a tool or use another
     mechanism.
  4. Distribution notices/licensing: the APK currently stages Alpine notices from
     `vendor/appine/android/app/src/main/assets/notices/`. Bundling Debian means
     shipping notices and source offers for its 78 packages (GPL/LGPL packages
     included); upstream Appine avoided distributing Debian by downloading it on
     request. If Debian is downloaded on first use, the APK size issue disappears
     but creation needs network and a trusted download host/retry path.
- Rollback: revert the seed asset/fetch task to Alpine. New stores again get Alpine;
  existing Debian stores (and Alpine stores) stay usable because the runtime and
  backup validation support both. Avoid persisting a "selected distribution" setting;
  the seed at creation time is the only source of truth.
- Client scripts cannot assume `apk` for existing stores after the switch. Clients
  should detect the package manager (`command -v apt-get >/dev/null && ... || apk ...`
  or read `/etc/os-release`) or document Debian and Alpine install paths. Porthole
  contract v2 does not expose the distribution; that is consistent with no
  distribution selection in the product.

## Gateway installation implications for clients

The reference lifecycle is a client running a gateway install script and then
`run(["gateway", "--listen", "127.0.0.1:8787"], keepRunning = true)` (see
[workspaces-for-apps.md](workspaces-for-apps.md)). Both seeds are minimal:

- Debian base has no `curl`, `wget`, `ca-certificates`, `nodejs` or `npm`. With
  workspace network on, a client needs first:
  `apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates curl`
  then its installer; for Node gateways, `apt-get install -y --no-install-recommends nodejs npm`
  (Debian trixie node 20) or download the official glibc Node tarball (verified by
  upstream survey). After installing `ca-certificates`, HTTPS works.
- Alpine base has `apk`, busybox `wget`/`nc`, `ca-certificates-bundle`, but no curl or
  node. A client needs `apk add --no-cache ca-certificates curl nodejs npm` for a
  Node gateway; glibc-only binaries and npm packages with prebuilt glibc addons need
  musl rebuilds/`gcompat`, and some fail (e.g. GitHub Copilot CLI in round 103).
- Neither seed provides systemd/OpenRC supervision. Installers must not expect
  `systemctl`/`rc-service` to persist the gateway; clients pass `keepRunning=true`
  and Porthole restarts it and reconnects via the workspace API, port streams and
  contract v2. `policy-rc.d` in Debian prevents package daemons from starting during
  install.
- The reference gateway listen address `127.0.0.1:8787` avoids the runtime bug
  `porthole-p3t` (IPv4 client cannot reach an IPv6-wildcard listener on the private
  guest loopback); clients should bind IPv4 loopback or both families explicitly.
  Workspace port streams reach loopback even with the network switch off; network on
  is needed only for install/download.

## Device checks that would confirm the decision

No device/emulator was run in this research (no adb/device authorization). Compile-
and-run the following on the same authorized arm64 device for both seeds, recording
model, Android version and APK SHA-256:

1. **Provision and run**: create a fresh store from the candidate seed, verify
   `/etc/os-release`, shell execution, DNS via the stub (`getent hosts deb.debian.org`),
   and network policy (network off fails, on works).
2. **Apt/dpkg in a brokered workspace**: with network on, run
   `apt-get update`, then install a package with maintainer scripts/triggers
   (`ca-certificates`, `tzdata`, `openssh-server` or `nodejs npm`), verify exit 0,
   no `fchdir`/script errors, `dpkg --audit` clean and `dpkg -l` status `ii`. This is
   the first failing operation to check against `porthole-7i1`.
3. **Gateway lifecycle**: install a representative gateway (Node/glibc), start it
   `keepRunning=true`, connect over a port stream, kill the client process and
   reconnect, recover after worker death and reboot, exercise Stop and Detach.
4. **Compare both seeds on the same device/workload**: APK asset size (or download
   time), store disk before/after gateway install, provisioning time, gateway cold
   start, steady-state worker/guest memory and CPU (`guestCpuTime`/machine memory
   reporting), and check Android 14/4K + Android 17/16K page sizes.
5. **Upgrade/rollback**: an existing Alpine store with saved note/files, owner grant,
   job history and keep-running command survives the seed change; export/import
   round-trip of both Alpine and Debian stores; rollback only changes new stores.


## Primary sources

- Alpine Linux download/release directory for the pinned minirootfs:
  https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/ (artifact
  `alpine-minirootfs-3.24.3-aarch64.tar.gz`, verified above).
- Debian 13 (trixie) release information: https://www.debian.org/releases/trixie/
- debuerreotype (the reproducible Debian rootfs/image builder used by Debian's
  official Docker images): https://github.com/debuerreotype/debuerreotype ; pinned
  artifact location:
  https://github.com/debuerreotype/docker-debian-artifacts/tree/e36653f9967231373aeba7cff2102fd004ac4f4a/trixie/oci/blobs
- Debian deb822 package source format:
  https://wiki.debian.org/Deb822 ; `policy-rc.d` for preventing service starts
  without an init system: https://wiki.debian.org/PolicyRcD
- Node.js official Linux ARM64 glibc builds: https://nodejs.org/en/download
- Appine runtime fork evidence in this repository's `vendor/appine` history:
  `fabeedc9:docs/rounds/69-glibc-probe.md`,
  `fabeedc9:docs/rounds/99-choose-rootfs.md`,
  `fabeedc9:docs/rounds/103-ai-cli-survey.md`,
  `fabeedc9:docs/rounds/149-ubuntu26-survey.md`,
  `fabeedc9:docs/rounds/190-settings-default-alpine.md`,
  `fabeedc9:docs/rounds/203-mirror-keeps-lines.md`,
  `fabeedc9:android/app/src/main/java/io/github/mthli/appine/Rootfs.kt`,
  and Stage-4 survey result commit `f3e3165b`.
