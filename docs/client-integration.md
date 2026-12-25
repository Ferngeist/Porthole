# Integrate an app with Porthole workspaces

Porthole contract version 2 lets an Android app provision a private Linux workspace, install and
supervise a gateway, reach its loopback ports and reconnect after the client exits. The v0.1 guest
base is Debian 13 (glibc, `apt`); it includes `bash` and Perl but not `curl`, `ca-certificates`,
Node.js or Python. Workspaces created by earlier builds stay on Alpine (`apk`), so an installer that
must support both should read `/etc/os-release`. Porthole does not know about gateways or installers: the app drives both with commands in its workspace. The
user only approves access in Porthole and manages permissions or revocation there.

The complete example is the `exampleClient` module (`com.tamimarafat.porthole.example`).
It uses only the public API in `porthole-api`; no Porthole internal class is referenced.

## Client manifest

Declare Porthole's package. No permission is needed:

```xml
<queries>
    <package android:name="com.tamimarafat.porthole" />
</queries>
```

Declare the package, not the provider authority: Android 11 forgets `<provider>` queries at the
second boot after the client is installed, and the client then cannot find Porthole until it is
reinstalled.

Porthole 0.2.0 and earlier also check `com.tamimarafat.porthole.permission.CONNECT_SERVICE`. To
work with those versions, keep requesting it with `<uses-permission>`; Android grants it only to
clients installed or updated while Porthole is present. Later versions ignore it.

Calls go to `WorkspaceApi.URI` (`content://com.tamimarafat.porthole.discovery/workspace`) with
`ContentResolver.call`. Port streams use `ContentResolver.openFileDescriptor` with
`WorkspaceApi.streamUri(key, port)` in `rw` mode. Porthole identifies the caller from the Binder
UID, package and signing certificate; the app does not send an owner or package name.

Every call except `contract` carries `WorkspaceApi.CONTRACT = WorkspaceApi.VERSION` in its extras.
Every reply carries `CONTRACT`; reject a reply without the expected version as unavailable.

## Build and run the example

```sh
./gradlew :exampleClient:assembleDebug
```

Install Porthole and `exampleClient-debug.apk`, launch **Porthole Gateway Example**, and use the
buttons in order:

1. **Request workspace** asks Porthole for the key `gateway` with the network switch requested.
2. **Install gateway** runs a setup command inside the workspace. The example writes a
   self-contained `/usr/local/bin/porthole-gateway` using the guest's Perl. A real app
   substitutes its own installer command (for example `apt-get install` or a download), with network
   requested if the installer needs the internet.
3. **Start gateway** starts that command with keep running enabled.
4. **Connect** opens a port stream to IPv4 guest loopback (`127.0.0.1`) port 8787 and sends
   `GET / HTTP/1.0`.
5. Close the example process, launch it again, and tap **Reconnect**. The fresh process calls
   `workspace`, finds the saved keep-running command and reads its output again; **Connect** still
   reaches the running gateway.
6. **Stop gateway** sends `stop` for that command, cancelling its restarts.
7. Detach or delete the workspace in Porthole and try **Connect**, **Reconnect** or **Stop
   gateway** again; the example reports that access is not granted.

No step requires typing a command in Porthole or preparing the guest by hand. The approval dialog
and the Android permission prompts are the only user interaction outside the example.

## Consent and denial

Call `requestWorkspace` with the workspace `key` and `network` flag:

```kotlin
val extras = Bundle().apply {
    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
    putString(WorkspaceApi.KEY, key)
    putBoolean(WorkspaceApi.NETWORK, wantNetwork)
}
val reply = contentResolver.call(WorkspaceApi.URI, WorkspaceApi.REQUEST_WORKSPACE, key, extras)
```

The first request for a key returns `APPROVAL`, a `PendingIntent`. Launch it with
`StartIntentSenderForResult` while the client is resumed and in the foreground. Porthole's dialog
shows the requesting app, its certificate fingerprint, the workspace name and whether network
access is requested.

- On **Allow**, the result is `RESULT_OK` and Porthole creates the workspace, owned by the app.
  Call `requestWorkspace` again: it now replies `WORKSPACE` and `GRANTED = true`.
- On **Don't allow** or dismissal, the result is `RESULT_CANCELED`; no workspace or owner record
  is created. Show that access was denied and let the user request again. Porthole keeps no store
  for a denied request.
- If the workspace already exists for this app and `network = true` would turn on a disabled
  network switch, Porthole asks for approval again. If network is already allowed, the request
  returns granted without a dialog.

Approval is one-shot and short-lived. Always launch the `PendingIntent` from a visible activity;
do not cache it or launch it from a background service. An app can have eight keys waiting for
approval; a request for another key cancels the oldest.

## Install the gateway and check output

After consent, run ordinary argv commands with `run`. The example installs its gateway as a
one-shot command (`keepRunning = false`) and waits for it to exit:

```kotlin
val runExtras = Bundle().apply {
    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
    putString(WorkspaceApi.KEY, key)
    putStringArray(WorkspaceApi.ARGV, arrayOf("sh", "-c", installScript))
    putBoolean(WorkspaceApi.KEEP_RUNNING, false)
    putString(WorkspaceApi.CWD, "")
    putStringArray(WorkspaceApi.ENV, emptyArray())
}
val reply = contentResolver.call(WorkspaceApi.URI, WorkspaceApi.RUN, key, runExtras)
```

Commands are argument arrays, not shell text. To run a script line, pass `sh -c` explicitly.
Commands run as root inside the isolated guest; they cannot reach Porthole's private host paths.
The `run` reply contains either `COMMAND` (the command id), `ACTIVATION_REQUIRED` with an
`ACTIVATION` `PendingIntent`, or a refusal `REASON`.

Read output with `read`, passing the command id and the current byte `OFFSET` (start at `0`).
Each reply carries `STATE`, `OFFSET`, `OUTPUT` and, when the command exited, `EXIT_CODE`.
Advance the offset to the returned `OFFSET` plus the number of returned output bytes and repeat
while `STATE` is `running` (`WorkspaceApi.STATE_RUNNING`). Terminal states are `exited`,
`cancelled`, `failed` and `gone`; an `exited` command has its exit code. A failed command should
be treated as an installer or application failure, not as access loss. The example shows the
installer output; wait until it reports `exited 0` before tapping **Start gateway**.

Do not concatenate user input into shell scripts without quoting. A real installer can be
downloaded and run by the workspace command, or an existing binary can be copied into the
workspace and started.

## Foreground activation and Android permissions

`run` may reply `ACTIVATION_REQUIRED = true`, `REASON = "activationRequired"` and an `ACTIVATION` `PendingIntent`.
That PendingIntent is one of:

- Porthole's activation activity, which starts Porthole's foreground service and finishes;
- Porthole's Jobs screen, to let the user allow notification permission; or
- Android's battery optimization exemption screen for Porthole, needed by keep-running commands.

Launch the `PendingIntent` from a resumed, foreground activity, then retry the same `run` call
after the activity returns. Do not require `RESULT_OK`: the user may return from Android
settings with a canceled result even after granting the permission. If the retry is still
`activationRequired`, stop relaunching automatically and explain what to allow; let the user
tap the action again after granting it. This prevents a launch loop when a permission is denied
or an OEM blocks background starts.

Porthole needs:

- **Notification permission** (Android 13 and newer): Porthole requires notification permission
  for its workspace job service so its foreground notification is visible. Android itself does
  not require this permission for a foreground service, but Porthole refuses to start commands,
  including one-shot commands, when notifications are disabled or the channel is blocked.
- **Background running / battery optimization exemption**: keep-running commands must be
  restarted while Porthole is in the background and after a reboot. Porthole requests the
  Android battery optimization exemption and its UI gives OEM-specific background settings
  guidance (for example Samsung's Never sleeping apps, Xiaomi's Autostart, OnePlus/Huawei
  battery settings). An app cannot grant these permissions for Porthole.

If the user denies a permission, report that Porthole needs it and leave the workspace request
and grant in place; the user can grant it later in Porthole or Android settings and retry the
command. If Android blocks Porthole's background start, the activation flow above brings
Porthole to the foreground so the service can start. While the client is in the background,
avoid calling `run` without a user action when activation is likely; the client cannot launch
the activation PendingIntent from the background.

## Start persistently

Start the gateway with `RUN` and `WorkspaceApi.KEEP_RUNNING = true`. The returned `COMMAND` is
the command's stable keep-running id. Porthole saves the command before starting it and restarts
it when it exits or when Porthole comes back after process death or reboot, if notifications and
background running remain allowed. Restarts back off from 1 second up to 5 minutes and reset
after a long healthy run.

A keep-running command is a normal supervised process, not an init service. The example gateway
listens on IPv4 guest loopback `127.0.0.1:8787`; point clients at `127.0.0.1` (not an IPv6 wildcard)
and bind the gateway to IPv4 loopback. Guest sockets stay private to the workspace and are reachable
only through Porthole's stream. Read its initial output to confirm it started before
telling the user it is ready.

## Read output and connect to a port

`read` returns retained output in chunks. Request it with the command id and byte offset:

```kotlin
val extras = Bundle().apply {
    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
    putString(WorkspaceApi.COMMAND, commandId)
    putLong(WorkspaceApi.OFFSET, offset)
}
val reply = contentResolver.call(WorkspaceApi.URI, WorkspaceApi.READ, commandId, extras)
```

Byte offsets are authoritative. `OUTPUT` may be empty while a command is still running; poll
with a small delay and a deadline so a silent command does not hang the UI. The example caps one
read session to a few seconds and stops once initial listener output appears or the command
reaches a terminal state.

Open a port stream only for the app's own workspace and a port where a command is listening:

```kotlin
val stream = contentResolver.openFileDescriptor(WorkspaceApi.streamUri(key, 8787), "rw")
stream.use {
    // Write a request, Os.shutdown(fd, SHUT_WR), then poll and read the response.
}
```

The descriptor is a bidirectional byte stream to the guest's loopback port. Nothing outside the
guest listens for it unless the user opens that port under **External access** in Porthole. That
serves it to every app on the phone or, if the user chooses, to every device on the local network,
until it is closed, the workspace is detached or deleted, or Porthole's process ends. Authenticate
requests in the gateway rather than relying on the port being private. Close the descriptor when
finished: an open stream keeps the
workspace's worker alive. Opening a stream can fail with `FileNotFoundException` for several
reasons: missing or revoked grant, no running machine, nothing listening on the port, or too
many streams. A stream failure alone does not establish revocation: call `workspace` to
distinguish revoked access (`granted = false`) from an unavailable service and from a stopped or
misconfigured gateway. The example sends an HTTP/1.0 request, shuts down its write side, reads
until the gateway closes the connection (or a timeout), and closes the descriptor.

## Reconnect after the client exits

The client process may be killed at any time; do not keep authorization or command ids as the
only source of truth. On a fresh process, call `workspace` with the original key:

```kotlin
val extras = Bundle().apply {
    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
    putString(WorkspaceApi.KEY, key)
}
val status = contentResolver.call(WorkspaceApi.URI, WorkspaceApi.WORKSPACE, key, extras)
```

While access remains granted, the reply contains `WORKSPACE`, `GRANTED = true`, `NETWORK`, the
caller's `LIVE` command ids and its saved `KEEP_RUNNING` command ids. Use the keep-running id to
read output again and `streamUri(key, port)` to reconnect to the gateway. A saved keep-running
command in restart backoff has no live run yet: reading it may return the previous retained
run's terminal `STATE` (`exited` or `failed`), or `STATE = gone` when no job for that id is
retained (for example after Porthole restarted during backoff). The `KEEP_RUNNING` list still
proves the command is saved and will restart; tell the user it is restarting and retry later
rather than treating either reply as deletion or revocation. A keep-running command's id
survives Porthole restarts; a one-shot command id is only listed while it is live.

Data written in the workspace persists across client exits and Porthole restarts. The example
installs its gateway into `/usr/local/bin`, so a fresh client process needs no reinstall; it
just reconnects.

## Stop a command

Call `STOP` with the command id:

```kotlin
val extras = Bundle().apply {
    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
    putString(WorkspaceApi.COMMAND, commandId)
}
val reply = contentResolver.call(WorkspaceApi.URI, WorkspaceApi.STOP, commandId, extras)
```

`STOP` applies to one command and replies with `STATE`. There is no Stop all action in Porthole
or the contract; the user and the client stop commands individually. Stopping a keep-running
command removes its saved entry and cancels pending restarts, including during backoff and when
no live run exists. The reply's `STATE` is whatever the command is now:

- A saved command with no associated job in this Porthole process replies `cancelled`.
- A saved command during restart backoff whose previous run is still retained replies that
  previous terminal state, for example `exited` or `failed`, not necessarily `cancelled`.
- A live run replies `running` while the worker stops it and ends `cancelled`; it is not
  restarted.

In every case the saved entry is gone, so confirm with `workspace` that the id is absent from
`KEEP_RUNNING` instead of requiring the `STOP` reply to be `cancelled`. `STOP` also clears the
keep-running association with the id returned by `run`, so later `read` calls with that stable
id reply `gone` while the live run finishes or its history remains; Porthole's Jobs screen still
shows the history. A one-shot command's id remains readable after Stop. Other commands in the
workspace continue. Only the owning app can stop its command by id; unknown or foreign ids
reply `state = gone`. Stopping again is harmless.

The example stores its gateway command id per workspace key and only stops that id, so editing
the key cannot stop another workspace's gateway or an unrelated one-shot command.

Stop is not revoke: it ends one command and leaves the workspace, its files and other commands
intact. If the app wants to shut down its gateway, stop the gateway command; no separate
shutdown protocol is needed.

## Revocation and grant loss

A workspace grant ends when the user chooses **Detach** or **Delete** in Porthole, or when the
app is uninstalled or reinstalled with a different signing certificate. Detach stops the app's
commands and restarts, closes its streams and preserves the store as the user's workspace.
Delete confirms permanent data loss, tears down the workspace and removes the store. In both
cases the previous app grant is gone and the app cannot address the workspace by its old key.

Do not cache a successful grant; recheck `workspace` when an operation fails:

- Definitive grant loss: `workspace` replies `GRANTED = false` with `REASON = "notGranted"`, or
  `run`, `read` or `stop` replies `REASON = "notGranted"`. For `read`/`stop` on a known
  caller-owned command that reply also carries `STATE = "gone"`.
- `STATE = "gone"` without `REASON` is not revocation. It only means that command id does not
  resolve for the caller now: it may be unknown, belonged to another caller, was cleared by
  `STOP`, or Porthole restarted without retaining its job. Treat it as a missing command, not
  lost workspace access.
- Opening a stream can fail with `FileNotFoundException` for several reasons: missing or
  revoked grant, no running machine, nothing listening on the port, or too many streams. A
  stream failure alone does not establish revocation.
- A missing provider, invalid `CONTRACT` reply or unavailable service is also not revocation.

Before discarding workspace ids or telling the user access was revoked, call `workspace` for the
key. If it replies `GRANTED = false` with `REASON = "notGranted"`, access is revoked: discard
command ids, close open streams and ask the user to request the workspace again. If `workspace`
itself is unavailable (no reply or wrong contract), report Porthole as unavailable without
claiming revocation. If `workspace` replies `GRANTED = true`, access remains valid: treat a bare
`gone` as a missing command and a stream failure as a stopped or misconfigured gateway or
missing machine, then use the returned `KEEP_RUNNING`/`LIVE` ids to recover.

The example rechecks `workspace` on stream failures, reconnect and Stop, distinguishes an
unavailable service from revocation, and does not treat a bare `gone` as lost access.

On confirmed revocation, request the workspace again to start a new approval flow. A detached or
deleted workspace is not silently reattached; Porthole creates a new workspace with a unique
name for the same key after approval. Uninstall or a changed signing certificate also makes the
old workspace unowned, owned by the user.

A denial at the approval dialog is different from grant loss: denial creates no workspace,
whereas grant loss follows a workspace that existed and was later revoked. After either one,
requesting again is safe and shows approval when Porthole requires it.

## Restricted background execution and recovery guidance

Android can limit or interrupt Porthole's execution even after permissions are granted:

- Porthole requires notification permission (Android 13 and newer) before it will run its
  workspace job service, so commands including one-shot commands are refused while
  notifications are disabled or blocked. This is Porthole's policy for a visible stop control,
  not an Android requirement for foreground services. Request the permission through the
  activation flow before retrying; do not try to start commands in a loop.
- Without battery optimization exemption or OEM background allowance, keep-running commands
  can stop while the screen is off or the app is in the background. Send the user through the
  activation flow, ask them to allow background running in Porthole's Jobs screen or Android
  settings, then retry. Porthole's Jobs screen shows the relevant per-OEM setting.
- On boot, Porthole restarts its foreground service when keep-running commands are saved and
  notifications are allowed. If Android denies that background start, the saved commands start
  when the user next opens Porthole. Do not assume a gateway is continuously up; reconnect by
  calling `workspace` and reading the saved command again, and start it again if it is absent.
- If Android stops Porthole's process or the workspace worker dies, live one-shot commands are
  reported as interrupted/failed in Porthole's job history with an explanatory reason.
  Keep-running commands are restarted with backoff unless the user stopped them. A client that
  sees `failed`, `cancelled` or `gone` should explain the state and let the user start the
  command again; it must not silently retry a command the user stopped.
- If the user explicitly taps **Stop**, do not restart it automatically. The client can start a
  new command only in response to a user action, which creates a new command id.

Clients should surface these states in their own UI instead of trying to work around Android
restrictions. Porthole's Jobs screen is the source for job status, output and individual Stop.

## Error reference

| `REASON` | Meaning | Client action |
| --- | --- | --- |
| `notGranted` | Grant detached, deleted, revoked or caller identity no longer matches. | Drop ids/streams; explain; request workspace again. |
| `invalidArgument` | Missing/invalid key, argv, cwd, environment or port. | Fix the request; do not retry unchanged. |
| `busy` | Workspace has too many live commands/workers or is shutting down. | Show busy; let the user retry later. |
| `failed` | The command could not be admitted or the workspace store failed. | Show failure; check workspace state. |
| `unavailable` | Client-side: provider missing, wrong contract version or no reply. | Check Porthole installation/version; show unavailable. |

`STATE = gone` without a `REASON` is not `notGranted`; recheck `workspace` before discarding
access. `activationRequired` is not an error: launch the returned `ACTIVATION` intent and retry,
then show permission guidance if it persists.
