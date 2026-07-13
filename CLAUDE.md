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
The executables in `app/src/main/res/raw/` — `unison`, `ssh`, `dropbearconvert` — are
prebuilt binaries, not built here. `MainActivity.copyBinary()` copies each into
`getFilesDir()` on first launch and `chmod 500`s it. It also creates `.unison/` and `.ssh/`
under `filesDir`.

**ABIs / fsmonitor.** All binaries are now **aarch64 (`arm64-v8a`)**, which is why `minSdk` is
21 — ARM64 devices only exist from API 21 (Android 5.0) up. `unison` is a **Termux** aarch64
build (unison 2.53.5, dynamically linked against `libc`/`libm`/`libdl`; its ELF `RUNPATH`
still points at `/data/data/com.termux/files/usr/lib`, which is how you can tell). To
regenerate it, `pkg install unison` in Termux (or rebuild from source there). **16 KB pages:**
this binary's LOAD segments are only 4 KB-aligned, so it is *not* compatible with 16 KB-page
devices (Android 15+); a replacement must be relinked with
`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` (current Termux packages are
already 16 KB-aligned). Verify with `readelf -lW app/src/main/res/raw/unison` — every `LOAD`
line should show `Align 0x4000`. `ssh` (Dropbear `dbclient`) and
`dropbearconvert` are the **statically-linked** Dropbear 2019.78 aarch64 builds from
static-binaries.gitlab.io/dropbear — being static, they need no `/system/bin/linker64` or
`LD_LIBRARY_PATH`. Since these binaries are exec'd directly rather than packaged as JNI libs,
Gradle applies no ABI filtering and won't catch a mismatch; a wrong-arch binary only fails at
runtime with an exec/format error.

There is **no `unison-fsmonitor`** binary — it was removed (no matching aarch64 build exists
yet). Because of that, `UnisonService` no longer passes `-repeat watch` (see below); real-time
watch mode is disabled until an aarch64 `unison-fsmonitor` is built and re-added to `raw/`,
the `copyBinary` loop, and the unison invocation.

Everything runs via `Runtime.getRuntime().exec(...)` with a hand-built environment
(`HOME`/`PATH`/`LD_LIBRARY_PATH` all pointing at `filesDir`) and `filesDir` as the working
directory. This is why the binaries are invoked as `./unison`, keys live at `.ssh/dbr_key`,
etc. — all paths are relative to `filesDir`.

> **KNOWN BLOCKER — W^X: exec from `filesDir` is denied on Android 10+.** The current design
> copies the binaries into `getFilesDir()`, `chmod 500`s them, and `exec`s `./unison`. With
> `targetSdk 34`, on **Android 10+ (API 29+)** SELinux runs the app in the `untrusted_app`
> domain, which has **no execute permission on `app_data_file`** — so `exec("./unison")` fails
> with `error=13, Permission denied` before the binary ever loads. This affects `unison`,
> `ssh`, and `dropbearconvert` alike, on essentially every current device (it only works on
> pre-Android-10, or with `targetSdk < 29`). The ELF itself is otherwise loadable (PIE,
> `/system/bin/linker64`, non-exec stack, only public system libs needed). **Fix:** ship the
> executables as native libs — package them in the APK as `lib/arm64-v8a/libunison.so` (etc.)
> and exec from `getApplicationInfo().nativeLibraryDir`, which is a read-only mount that *is*
> allowed to execute for `targetSdk 29+` (this is how Termux runs its own binaries). This is a
> separate problem from the 16 KB-page alignment above; both must be fixed for the app to work
> on a modern device.

### Config flow (MainActivity.SettingsFragment)
The user points two preferences at files on external storage: `config_file` (a Unison `.prf`
profile) and `key_file` (an OpenSSH private key). On `onSharedPreferenceChanged`:
- the profile is `cp`'d to `filesDir/.unison/default.prf`;
- the key is converted from OpenSSH to Dropbear format via `./dropbearconvert` into
  `.ssh/dbr_key` (the bundled `ssh` is Dropbear's `dbclient`, not OpenSSH).

Run buttons are only enabled once a valid profile is present. See `sample.prf` for the
expected profile format.

### Two run modes (both are `Service`s that exec unison)
- **`SingleRunService`** — one-shot sync. Runs `unison -batch ...` once, streams output, then
  `stopSelf()`. Bound by `ServiceOutputActivity` (launched with `background=false`).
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
