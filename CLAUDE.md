# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An Android front-end (Java, `org.simeon.unison`) that runs the native
[Unison](https://github.com/bcpierce00/unison) file-synchronizer on-device. The app is
essentially a launcher, config manager, and status monitor around bundled native ARM
binaries — most of the real work is done by `unison` itself, driven over its stderr stream.

## Build / test

Gradle wrapper (Android Gradle Plugin 3.4.1, `compileSdk` 29, `minSdk` 21). Note the build
still uses `jcenter()`, which is deprecated — expect dependency-resolution friction on a
fresh machine.

```bash
./gradlew assembleDebug            # build debug APK -> app/build/outputs/apk/
./gradlew test                     # JVM unit tests (app/src/test)
./gradlew connectedAndroidTest     # instrumented tests, needs a device/emulator (app/src/androidTest)

# single instrumented test class/method
./gradlew connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.simeon.unison.ExampleInstrumentedTest#useAppContext
```

The `test`/`androidTest` sources are only the default Android stubs; there is no real test
suite yet.

## Architecture

### Native binaries and the runtime layout
The executables `unison`, `ssh`, `dropbearconvert` are prebuilt binaries, not built here. They
ship as **native libraries** in `app/src/main/jniLibs/arm64-v8a/` — named `libunison.so`,
`libssh.so`, `libdropbearconvert.so` — so that Android extracts them into the app's
`nativeLibraryDir`, the one app-owned location that is allowed to be `exec`'d on Android 10+
(see the W^X note below). `android:extractNativeLibs="true"` (+ `useLegacyPackaging` in
`build.gradle`) forces them onto disk, and `keepDebugSymbols` stops AGP from trying to strip
them. On launch `MainActivity.linkBinary()` symlinks each into `getFilesDir()` under its plain
name (`unison` → `nativeLibraryDir/libunison.so`, etc.) and creates `.unison/` and `.ssh/`
under `filesDir`. The symlinks let the rest of the app keep invoking `./unison`,
`./dropbearconvert`, and let unison find `ssh` via `PATH=filesDir`, while the actual `exec`
resolves to the executable file in `nativeLibraryDir`. Symlinks are recreated every launch
because `nativeLibraryDir` can change across app updates.

**ABIs / fsmonitor.** All binaries are now **aarch64 (`arm64-v8a`)**, which is why `minSdk` is
21 — ARM64 devices only exist from API 21 (Android 5.0) up. `unison` is a **Termux** aarch64
build (unison 2.53.5, dynamically linked against `libc`/`libm`/`libdl`; its ELF `RUNPATH`
still points at `/data/data/com.termux/files/usr/lib`, which is how you can tell). To
regenerate it, `pkg install unison` in Termux (or rebuild from source there). **16 KB pages:**
this binary's LOAD segments are only 4 KB-aligned, so it is *not* compatible with 16 KB-page
devices (Android 15+); a replacement must be relinked with
`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` (current Termux packages are
already 16 KB-aligned). Verify with `readelf -lW app/src/main/jniLibs/arm64-v8a/libunison.so`
— every `LOAD` line should show `Align 0x4000`. `ssh` (Dropbear `dbclient`) and
`dropbearconvert` are the **statically-linked** Dropbear 2019.78 aarch64 builds from
static-binaries.gitlab.io/dropbear — being static, they need no `/system/bin/linker64` or
`LD_LIBRARY_PATH`. They are now packaged as jniLibs, so AGP *does* apply ABI filtering (the
APK is `arm64-v8a`-only); a wrong-arch binary would still only fail at runtime with an
exec/format error.

There is **no `unison-fsmonitor`** binary — it was removed (no matching aarch64 build exists
yet). Because of that, `UnisonService` no longer passes `-repeat watch` (see below); real-time
watch mode is disabled until an aarch64 `unison-fsmonitor` is built and re-added to
`jniLibs/` (as `libunison-fsmonitor.so`), the `linkBinary` calls, and the unison invocation.

Everything runs via `Runtime.getRuntime().exec(...)` with a hand-built environment
(`HOME`/`PATH`/`LD_LIBRARY_PATH` all pointing at `filesDir`) and `filesDir` as the working
directory. This is why the binaries are invoked as `./unison`, keys live at `.ssh/dbr_key`,
etc. — all paths are relative to `filesDir`.

> **W^X: why the binaries live in `nativeLibraryDir`, not `filesDir`.** On **Android 10+ (API
> 29+)** with `targetSdk >= 29`, SELinux runs the app in the `untrusted_app` domain, which has
> **no execute permission on `app_data_file`**. The app's earlier design (copy the binaries
> into `getFilesDir()`, `chmod 500`, `exec("./unison")`) therefore failed with `error=13,
> Permission denied` before the binary ever loaded. Shipping them as jniLibs and exec'ing from
> `nativeLibraryDir` (via the `filesDir` symlinks) fixes this — verified on Android 16 / SDK 36:
> `unison` now execs and runs. Note `exec` of a symlink *in* `filesDir` is allowed because
> SELinux checks the resolved target's context (`nativeLibraryDir`, exec-allowed), not the
> symlink. The 16 KB-page alignment issue above is still separate and unfixed.

### Config flow (MainActivity.SettingsFragment)
The user configures two things — `config_file` (the Unison profile *folder*) and `key_file` (an
OpenSSH private key) — through the **Storage Access Framework**, *not* by typing a path. Scoped
storage on Android 10+ blocks the old approach (a text-path `EditTextPreference` read via
`cp`/raw `File`) — arbitrary `/sdcard` paths aren't readable and the app never held the runtime
storage permission — so a plain-path field silently left the run buttons disabled. Both prefs
are now plain `Preference` items that launch a picker and read via `ContentResolver` (no storage
permission needed):
- **Profile** — picked with `ACTION_OPEN_DOCUMENT_TREE` (a *folder*, not a single file). Every
  `*.prf` in the chosen folder is enumerated with `DocumentFile` and copied into
  `filesDir/.unison/` under its own name. Picking the folder (rather than one file) is what makes
  profiles pulled in via unison `include <name>` directives work — `default.prf` plus the
  `common.prf` etc. it includes all land in `.unison/`. Existing `.unison/*.prf` are cleared
  before a successful copy so renamed/removed profiles don't linger; an unreadable folder (grant
  lost) leaves the previous copies in place.
- **Key** — picked with `ACTION_OPEN_DOCUMENT` (single file), streamed to a temp file, converted
  OpenSSH → Dropbear via `./dropbearconvert` into `.ssh/dbr_key.new`, then swapped over
  `.ssh/dbr_key` only on success (the bundled `ssh` is Dropbear's `dbclient`, not OpenSSH —
  `dropbearconvert` needs a real file path, hence the temp copy). Irrelevant for `socket://`
  roots, which use no ssh.

Each picked URI gets a **persistable read grant** (`takePersistableUriPermission`) and its
URI + display name are stored in SharedPreferences (`config_uri`/`config_name`,
`key_uri`/`key_name`; the folder's imported filenames in the `config_files` set), so the copies
in `filesDir` are refreshed from the source on every launch (surviving reboots) and the
summaries show the chosen folder/file names. Run buttons are only enabled once
`.unison/default.prf` is present. See `sample.prf` for the expected profile format.

**Local sync root → app-private storage (the FUSE-stall fix).** SAF covers *importing* the
profile/key, but unison reads/writes the sync **roots** by raw path. Writing a shared-storage
root like `/storage/emulated/0/...` goes through the **MediaProvider FUSE daemon** (the
`/dev/fuse` mount an app gets with `targetSdk 34` + all-files access), which **stalls
indefinitely on sustained large writes** — a large incoming file freezes mid-transfer at a
64 KiB boundary and the whole sync hangs, with no "Lost connection" line to trip the reconnect
logic (confirmed on device: the FUSE path hung twice on the same album, an app-private non-FUSE
root completed the identical 164 MiB in ~5 s). Termux avoids this only by pinning `targetSdk 28`
/ legacy storage, which hits the direct passthrough path (`/mnt/pass_through/.../emulated`, raw
f2fs) instead of the FUSE daemon.

So `SettingsFragment.rebaseSharedRoots()` rewrites any local root under `/storage/emulated/N`,
`/sdcard`, or `/storage/self/primary` — on every launch-time re-import, idempotently — to an
app-owned, non-FUSE directory: `getExternalFilesDir(null)/sync` (under `Android/data/<pkg>`,
served by the passthrough path, browsable via a file manager) preferred, falling back to
`getFilesDir()/sync` (internal `/data/data`) whenever `getExternalFilesDir()` returns null. The
`sync/` subdir keeps unison from ever treating `.unison`/`.ssh`/the binary symlinks as items to
sync; the remote `socket://`/ssh root is left untouched, and a `# was: ...` comment records the
original path.

`getExternalFilesDir()` returns null when the app's `Android/data/<pkg>` dir doesn't already
exist *and* the OS can't create it on demand: `getExternalFilesDir()` only runs the runtime
"prepare" path (`StorageManagerService.mkdirs` → `vold.setupAppDir`, which stamps app
ownership + SELinux label) when the dir is missing. On the dev device here (LineageOS 23.2 /
Android 16 nightly, moto edge 30 neo) that path fails silently — `W ContextImpl: Failed to
prepare .../Android/data/org.simeon.unison/files`, no vold log, and it survives reboot *and*
uninstall/reinstall. It is **not** a ROM-wide `Android/data` block (other apps have their dirs);
apps installed normally get `Android/data/<pkg>` created at install and never hit the broken
prepare path, whereas this `adb install`'d build has no such dir and does. Net effect: on this
device syncs land in internal storage (not browsable by other apps); on a stock ROM the external
branch is used.

Because the local root is now always app-private, the app needs **no storage permission at
all** — `MANAGE_EXTERNAL_STORAGE` and the old `hasAllFilesAccess()`/`ensureAllFilesAccess()`
gate were removed (the legacy `READ/WRITE_EXTERNAL_STORAGE` were already gone). Trade-offs:
synced files live in app-private storage and are **wiped on uninstall**, and when the internal
fallback is used (see above) they are not browsable by other apps. A root inside *another* app's
sandbox (e.g. Termux's `/data/data/com.termux/files/home/...`) was never reachable and still
isn't.

> **Archive-consistency gotcha.** unison keys its archive/fingerprint state (`.unison/ar*`,
> `fp*`) by the canonical **root paths**, so rebasing the local root starts a fresh archive pair.
> If you ever delete one side's archive by hand (or wipe `sync/`), unison aborts with "inconsistent
> state … archive is missing on some hosts" until the *other* side's matching archive is deleted
> too (or it's run once with `-ignorearchives`). Delete both halves to force a clean first-sync.

### Two run modes (both are `Service`s that exec unison)
Both exec `./unison default -batch ...` — the `default` positional arg names the profile so
unison loads `.unison/default.prf`. This is **required**: older unison auto-loaded `default.prf`
when invoked with no profile name, but the current Termux unison (2.53.5) only does so with *no
arguments at all*; passing option flags (`-batch`, `-sshargs`, …) without a profile name made it
print `Usage: unison [options]` and exit. Keep the profile name in both invocation arrays.
- **`SingleRunService`** — one-shot sync. Runs `unison default -batch ...` once, streams output,
  then `stopSelf()`. Bound by `ServiceOutputActivity` (launched with `background=false`).
- **`UnisonService`** — persistent background sync. Runs as a `startForeground` service with a
  status notification, and is `START_STICKY`. Supports pause/resume (SIGSTOP/SIGCONT via
  `kill`), and auto-reconnect on lost connection. It used to add `-repeat watch`, but that was
  removed with `unison-fsmonitor`; each process start is now a single sync pass, and
  persistence relies on the reconnect/`START_STICKY` restart logic.

`MainActivity` checks `Util.isServiceRunning(UnisonService.class)` at startup and, if the
background service is already live, routes straight to `ControlActivity` instead of the
settings screen.

### Output/status plumbing
All unison output arrives on the process **stderr** stream, read line-by-line in
`startProcess()`. Two channels fan out to bound activities via `OutputServiceBinder` /
`OutputServiceListener`:
- `broadcastUpdate(line)` — appends raw output to a shared `StringBuffer`, drives the
  live text view (`ServiceOutputActivity`).
- `broadcastStatus()` — signals a status change (icon/state), consumed by `ControlActivity`.

`UnisonService.processEvent()` is the heart of status handling: it matches each stderr line
against the `statusMsg` substring map (Connected / Looking for changes / Nothing to do /
Fatal error / Lost connection, etc.) plus two regexes (`rootPattern`, `filePattern`) to
derive the current state, update the notification small-icon (`res/drawable/{good,wait,
sync1,warning,error,disconnected}.png`), and push per-file changes onto `recentChanges`
(shown by `RecentFilesActivity`). Because state is inferred from parsing English log strings,
changes to unison's output wording will silently break status detection.

### Reconnection (UnisonService)
On a "Lost connection" line and if `auto_restart` is set, a `Timer` retries `reconnect()`
(initial 1s, then every 10s), which only actually restarts unison once
`Util.networkConnected()` is true. A registered `NetworkReceiver`
(`CONNECTIVITY_ACTION`) also kicks the retry timer when connectivity returns.
`BootCompletedReceiver` can auto-start the background service on device boot when
`start_boot` is enabled.

## Gotchas specific to this codebase

- Only non-interactive `-batch` unison mode is supported; unison is always invoked with
  `-perms 0 -dontchmod` because Android external storage lacks POSIX perms/symlinks.
- `Util.getProcessPid()` reads the private `pid` field of `java.lang.Process` via reflection
  — a documented hack, needed for the pause/resume SIGSTOP/SIGCONT feature.
- Preference keys are the contract between UI and logic: `config_file`, `key_file`,
  `auto_restart`, `start_boot`, `run_once`, `run_background`, `log`. They appear in
  `res/xml/root_preferences.xml` and are matched by string in the activities.
- `todo.md` tracks the author's known issues (safer service code, profile reload on restart,
  better status messages); worth consulting before larger refactors.
