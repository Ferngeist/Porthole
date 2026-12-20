# Workspaces for apps

Status: proposed. Replaces the managed-services design (signed bundles, HTTPS manifests, a separate
service runtime) with one model: workspaces that run commands, some of which keep running, and
that an app can own.

## Goal

An Android app can get a private Linux workspace on the phone, install software into it with
ordinary commands, keep a process running there, and talk to it over a local port, after one
approval. The user can see and stop everything in the app's workspace.

The reference case is an app running its local gateway:

```text
requestWorkspace("gateway", network = true)            → the user taps Allow
run(["sh", "-c", "curl -fsSL https://…/install.sh | sh"])  → read until exit 0
run(["gateway", "--listen", "127.0.0.1:8787"], keepRunning = true)
connect("gateway", 8787)                               → a stream to the gateway
```

Porthole knows nothing about gateways, installers or updates. The app drives those with commands.

### Non-goals

- Packaging formats, publisher keys or Porthole-side verification of software. What runs in a
  workspace is the owner's business; the isolated worker is the boundary.
- Inbound connections from outside the phone. Workspace ports are reachable only through Porthole.
- One app reaching another app's or the user's workspace.
- Init systems. A process that keeps running is supervised by Porthole, not by OpenRC.

## Concepts

There are three nouns.

| Concept | What it is |
| --- | --- |
| Workspace | An Alpine environment: one store, at most one machine. It has an owner (the user or one app) and a network switch. |
| Command | A process in a workspace, with its output, exit code and owner. With *keep running* it is restarted when it exits and started again after a reboot. A "service" is a command with keep running on. |
| Owner | Who controls a workspace. The user owns the workspaces they create. An app owns the workspaces it requested; the user can still see, stop and take over everything in them. |

There is no separate grant table. An app's access is its ownership of a workspace.

## Layers

```text
Surfaces      UI (Workspaces, workspace screen, Jobs) · API provider · approval activity
──────────────────────────────────────────────────────────────────────────────────────────
Workspaces    registry: name → store, owner, network        (workspace/)
Commands      admission, history, output, keep running      (commands/)
──────────────────────────────────────────────────────────────────────────────────────────
Machine       one worker per workspace: spawn, step, stop, forget, bridge,
              file broker, network broker                     (machine/)
──────────────────────────────────────────────────────────────────────────────────────────
Store         native inode store and browse ops              (native/)
```

Each layer calls only the layer below it. Konsist enforces the package dependencies.

### Store

Unchanged: `NativeStore`, `NativeBrowse`, the inode store under `noBackupFilesDir/workspaces/<name>`.

### Machine

The only code that talks to the isolated worker. One `Machine` per workspace, replacing
`WorkspaceWorker` and `ServiceWorker`; the worker has one protocol, replacing the job and service
modes of `AppineWorkerService`.

| Op | Request | Reply |
| --- | --- | --- |
| `INIT` | store broker, network broker, memory limit | ready |
| `SPAWN` | id, argv, cwd, env | accepted, or launch failed |
| `STEP` | id, offset, stop, memory limit | frame: state, offset, output, end, exit, memory used |
| `FORGET` | id | none |
| `BRIDGE` | port, one end of a socketpair | connected, or refused |
| `TERMINATE` | none | the worker exits |

- **Lifetime.** A machine is up while anything holds it: a live command, an open bridge stream or
  a file operation. It closes as soon as the last holder ends. Holding is a reference count in
  `Machines`, which also owns the per-store lock, so two machines can never open one store.
- **Files.** While a machine is up, host file operations go through its broker; while it is down
  they open the store directly. Callers do not see the difference.
- **Memory.** One pool shared by every machine, as `WorkspaceJobs.sharedMemoryLimit` does today.
- **Users.** Commands run as root in the guest. The worker process is the security boundary, and
  installers need root for `apk add` and `/usr/local`.

### Network

Guest sockets stay private (the runtime's `private_inet`): listening and loopback traffic never
leave the machine. A workspace with network on can also reach the internet, through the host:

1. The guest calls `connect` or a first `sendto` on a TCP or UDP socket, to a non-loopback address.
2. The kernel asks the host over the network broker: open this socket type to this address, for
   this workspace.
3. The host checks the workspace's network switch, opens and connects the socket with Porthole's
   own `INTERNET` permission, and returns the descriptor over Binder.
4. The kernel moves the guest socket onto that descriptor and uses the existing passthrough code
   from then on. Data does not cross Binder.

DNS: the workspace's `/etc/resolv.conf` names a private stub address. The kernel hands queries to
that address to the host, which answers with `android.net.DnsResolver`, so Private DNS and VPNs
apply as they do to any app.

The runtime change lives in the fork (`kernel/src/syscall/net.rs`, a broker op, the stub); the host
side is one broker endpoint and the policy check. Turning network off ends the workspace's open
host sockets.

### Commands

`WorkspaceJobs` becomes `Commands`: one admission path and one history for commands started from
the UI and by apps.

- **States:** starting, running, stopping, exited, stopped, failed, interrupted, as today.
- **Owner:** the user or the app that started it. The Jobs screen shows every command with its
  owner; the user can stop any of them.
- **Keep running.** A keep-running command is restarted after it exits, with backoff from 1 s,
  doubling to 5 min, reset after 10 min up. Stopping it clears keep running. Keep-running commands
  are saved, and start again when Porthole starts, including after a reboot.
- **Limits:** at most 4 machines up and 8 live commands per workspace, as today. Keep-running
  commands count against both.

### Workspaces

`LocalWorkspace` becomes the registry. Each workspace keeps its store at
`workspaces/<name>`; a host-side record beside it holds the owner and the network switch.

- **Owner record:** `user`, or an app's package name and the SHA-256 of its signing certificate.
- **App workspaces** are named by Porthole: `<app label>` made unique, with the app's key kept in
  the record, so an app's key never collides with the user's names.
- **Owner gone.** When the owner app is uninstalled, or reappears with another certificate, the
  workspace's commands stop and it becomes the user's. This is checked when the registry loads and
  on every API call, so no package broadcast is needed.
- **Delete** stops the workspace's commands, closes its machine and removes the store and record.

## App API

`porthole-api`, contract version 2, over the existing exported ContentProvider and its
`CONNECT_SERVICE` permission. Every call identifies the caller by `Binder.getCallingUid()`, its
package and its certificate digest.

| Call | Arguments | Reply |
| --- | --- | --- |
| `contract` | none | version |
| `requestWorkspace` | key, network | workspace, granted, or an approval `PendingIntent` |
| `workspace` | key | workspace, granted, network, live and keep-running command ids |
| `run` | key, argv, keepRunning, cwd, env | command id, or a reason it was refused |
| `read` | command, offset | state, offset, output, exit code |
| `stop` | command | state |
| stream URI | `content://…/workspace/<key>/port/<port>`, opened `rw` | a bidirectional stream |

- **Approval.** The first `requestWorkspace` for a key returns an approval `PendingIntent` that the
  app launches. The screen shows the app's name, icon and certificate fingerprint, the workspace,
  and network if requested. On Allow, Porthole creates the workspace and records the app as owner.
  Asking later for network on an existing workspace shows the screen again.
- **Commands** are `argv`, not shell text; an app that wants a shell runs `sh -c`. `read` and `stop`
  work only on the caller's own commands. An app reconnects to its keep-running commands after a
  restart through `workspace`.
- **Starting work in the background.** `run` and stream opens may need to start Porthole's
  foreground service while Porthole is not visible. That is allowed once the user exempts Porthole
  from battery optimization, which keep running needs anyway. Without it, `run` replies
  `activationRequired` with a `PendingIntent` the app launches to start the service.
- **Revoke.** The user can detach an app from a workspace (the workspace becomes theirs, the app's
  commands stop, its streams close) or delete it. The app's next call replies `notGranted`.

Contract version 1 (service discovery, signed fingerprints, per-run grants) is removed.

## Foreground and background

One foreground service, the current `WorkspaceJobService`, runs while machines are up or saved
keep-running commands await restart, and shows the workspace jobs notification. The Jobs screen
offers an individual Stop for each command; there is no Stop all action. A machine closes as soon
as its last command ends and its last stream closes; keep-running commands are restarted by
Porthole, including after backoff and reboot. The service stops once no machine is up, no
keep-running commands remain and its idle check elapses. `ServiceHostService` is removed.

At boot, a `BOOT_COMPLETED` receiver starts it when keep-running commands are saved. If Porthole's
process dies, its workers die with it; the service's restart brings the keep-running commands back.

## UI

- **Workspaces** lists every workspace. App-owned rows show the app's name and icon.
- **Workspace screen:** note, run a command, network switch, owner and Detach for app workspaces,
  Delete.
- **Jobs** shows every command with its workspace and owner; keep-running commands are marked and
  show their restart count.
- The Services tab and the package install screen are removed.

## Security

- The isolated worker is the boundary. Root in the guest, the app's commands and anything they
  download stay inside it.
- The store reaches the worker only through the broker, as today. Host sockets reach it only
  through the network broker, as single connected descriptors, and only for workspaces with
  network on.
- Nothing listens outside the guest. A workspace port is reachable only by its owner app, through
  a stream Porthole opens.
- App identity is the package name plus the signing certificate digest; a reinstall with another
  key is a different app.

## What is removed

- `servicepackage/`: bundle and manifest parsing, signature checks, the package store and index,
  the update gate and the install activity.
- `servicehost/`: `ServiceRuntime`, `ServiceWorker`, `ServiceImage`, `ServiceHostService`,
  `ServiceSharing`, `ServiceCommands`, `ServiceJobWorker`, the version 1 provider.
- The worker's service mode and `ServiceJobNative`; the Services tab.

Kept and moved: the bridge and relay (`ServiceRelay`, the worker's `BRIDGE`), the approval
activity, the provider shell and the command protocol from the version 1 command access.

## Build order

Each step ships on its own and leaves the gate and the device tests green.

1. **Network.** Outbound TCP, UDP and DNS for a workspace with network on. Spike the socket move
   in the runtime first; if moving a socket after options are set is not clean, decide at
   `socket()` time from the switch. Done when `apk add` and `curl https://…` work in a workspace
   with network on and fail with it off.
2. **Keep running.** Restart with backoff, saved across Porthole restarts and reboots. Done when a
   killed keep-running command comes back, and comes back after a reboot.
3. **Workspace ports.** `BRIDGE` in the workspace machine, stream URIs per workspace. Done when a
   stream reaches a listener started by a command.
4. **App ownership and contract version 2.** Owner records, the approval, `requestWorkspace`,
   `run`, `read`, `stop`, owner-gone handling. Done when the client app installs and runs a
   listener in its workspace and connects to it, and loses access when detached.
5. **One machine.** Merge the worker modes and `WorkspaceWorker`/`ServiceWorker` into `Machine`,
   with reference-counted lifetime.
6. **Remove the service stack** and contract version 1.

## Open questions

- **Local network.** Whether network on should also reach private addresses on the user's network,
  or the internet only, given Android's local network permission.
- **Per-app limits.** Whether an app may own several workspaces, and how many.
- **Data from version 1.** Installed services' data stays in the old data directory; it can be
  imported as a user workspace or dropped. No one but the developer has any.
