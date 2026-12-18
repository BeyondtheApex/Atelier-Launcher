# Launcher Link

Install matching launcher and Runner APKs. Updating an existing installation requires its original signing key.

Build on Windows x64 with Rust MSVC, Visual Studio C++ Build Tools and libclang. Package
`target/release/launcher-link.exe`, `install.ps1` and the signed WinFsp 2.2.26323 MSI.
Run the installer once. It requests elevation only for installing WinFsp when needed.

## Pair once

Install both APKs and keep the phone and computer on the same LAN. In Desktop Projects,
open More → Launcher Link, generate a pairing code and transfer it privately to the
Windows clipboard. Select the tray's clipboard pairing command. Generating another code
disconnects the old pairing. An upgrade keeps the existing pairing and shares only its
previously authorized project. Use Copy MCP Configuration in the tray and restart the
MCP client after upgrades. The stdio command starts the tray on demand.

In each project's Agent settings, check **Allow remote Agent access** to share it.
The built-in desktop stays read-only. Clearing the checkbox cuts off live SFTP access.
The computer cannot select the phone's default desktop, activate builds or roll them back.

## Work from the computer

1. Check `device.status` and `projects.list`. If multiple devices are enabled, include
   `device` from `device.list`. Select an authorized project with `projects.select` and its
   `projectId`, or create one with `projects.create` and a `name` and unique `requestId`.
   `projects.copy` also takes a shared `sourceProjectId`. New projects and copies are
   shared and selected automatically. Retry the same request with the same ID.
2. Call `workspace.open` with an absolute `workspaceRoot`. Edit files under its returned
   `.phone/<device-id>-<project-id>` path using ordinary file tools. WinFsp saves via
   SFTP directly to the Runner draft. Multiple projects can stay mounted. Selection is
   per MCP stdio session and device. Pass `projectId` explicitly to target a project,
   including on the first call. Opening a mount selects its project for that session.
3. Call `preview.start` with `mode` set to `jit` and a new `requestId`. Poll
   `preview.current` for readiness. Save and call `workspace.reload` with `workspaceRoot`
   and the changed project-relative Dart `paths`. For AOT, use `build.start` with
   `mode` set to `aot`, poll `build.status` and pass its `artifact` as `build` to
   `preview.start`. Use `preview.restart` and `preview.stop` with the same mode and a
   fresh request ID per action. These operations need no per-launch approval.
4. Use `workspace.close` with the same root and project to unmount. Pausing a device or
   quitting the tray also unmounts workspaces. The phone supports four active transfers.
   On `workspace_expired`, reopen the mount and read the current files before editing.

## Git on the phone

The MCP client discovers Git tools from the connected phone. Refresh the tool list
after updating the phone. A shared project uses the same draft and Git index as the
phone's version management screen. Save any edits before reading status.

1. Select a shared project or pass `projectId`. Call `git.status`. If it returns
   `repository_missing`, use `git.init` to enable version control on `main`.
2. Use `git.diff` with a project-relative `path` and `staged` set to false or true.
   For long results use `nextOffset` as the next `offset`.
3. Pass the latest `snapshot` and an explicit `paths` array to `git.stage` or
   `git.unstage`. Review the staged changes before calling `git.commit` with the
   current `snapshot` and a `message`. A commit includes all staged paths.
4. Configure the active remote and credentials on the phone. Pass both `snapshot`
   and `target` from fresh status to `git.fetch`, `git.pull` or `git.push`.
   Pull requires a clean draft. Inspect conflicts with `git.conflict` using `target`,
   `path` and `side` (base, ours or theirs). Use `git.resolve` with both tokens
   and one resolution per conflicting path. Review permission changes on the phone.

Refresh status after an interrupted operation or a revision conflict before retrying.
The mount exposes the working files only. Git operations run on the phone.

## Shared Dart sources

Use `packages.createShared` with a Dart package `name` to create and link it to the
selected project. Optionally supply a local release `version` to start with its source.
Use `packages.shared` to list packages and `packages.link` with the same name in another
project. The phone offers the same actions under Project dependencies. These packages
are shared across the device user. Any authorized project can link and edit them.

Edit `packages/<name>/lib/<name>.dart` directly. All linked mounts see the same files.
Use `workspace.reload` with the changed paths for each running JIT preview. For changes
to package dependencies, run `packages.resolve` in each consumer and restart previews.
Sibling packages can depend on one another via `path: ../other_package`.

Use `packages.remove` to remove a direct dependency. A transitive dependency stays linked
while needed. Remove unused shared sources explicitly on the phone. Same-device copies
retain the links. Builds and exported archives freeze regular files, so an imported ZIP
has its own sources. Published versions and Android native plugins remain separate.

## One-time Android settings

Check Launcher Link → Background connection settings. Allow associated startup of
Development Runner by Search Desktop on phones that restrict it. Allow background
activity for both apps if the OS stops the connection. The service retries Runner
connections automatically. For `preview_launch_blocked`, keep the phone unlocked and
allow background windows or Display over other apps for Search Desktop. Retry with a
fresh request ID. `overlayAllowed` reports the Android permission only. OEM background
policies can still apply. For foreground-only testing, open Search Desktop first.
Offscreen rendering is also available through `dart.start`.

## Test

The Windows mount smoke test uses WinFsp and Python's `paramiko`.

```powershell
cargo build --locked
python tests/mount_smoke.py target/debug/launcher-link.exe
```
