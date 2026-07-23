# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An Android front-end (Java, `org.simeon.unison`) that runs the native
[Unison](https://github.com/bcpierce00/unison) file-synchronizer on-device. The app is
essentially a launcher, config manager, and status monitor around bundled native ARM
binaries — most of the real work is done by `unison` itself, driven over its stderr stream.

## Build / test

Gradle wrapper (Gradle 8.14.5, Android Gradle Plugin 8.13.2, `compileSdk` 34, `targetSdk` 34,
`minSdk` 28). Repositories are `google()` + `mavenCentral()`. `minSdk` is 28 because the bundled
unison imports API-28 libc symbols — see the ABIs note below; it is not a UI/API constraint.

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
The executables `unison`, `unison-fsmonitor`, `ssh` are prebuilt binaries,
not built here. They ship as **native libraries** in `app/src/main/jniLibs/arm64-v8a/` — named
`libunison.so`, `libunison-fsmonitor.so`, `libssh.so` — so that Android
extracts them into the app's
`nativeLibraryDir`, the one app-owned location that is allowed to be `exec`'d on Android 10+
(see the W^X note below). `libandroid-shmem.so` rides along too, but unlike the others it is a
*real* shared library rather than a disguised executable — `unison` and `unison-fsmonitor` pull
it in via `DT_NEEDED` at startup, so it is never symlinked and never exec'd.
`android:extractNativeLibs="true"` (+ `useLegacyPackaging` in
`build.gradle`) forces them onto disk, and `keepDebugSymbols` stops AGP from trying to strip
them. On launch `MainActivity.linkBinary()` symlinks each into `getFilesDir()` under its plain
name (`unison` → `nativeLibraryDir/libunison.so`, etc.) and creates `.unison/` and `.ssh/`
under `filesDir`. The symlinks let the rest of the app keep invoking `./unison`,
and let unison find `ssh` and `unison-fsmonitor` via `PATH=filesDir`, while
the actual `exec` resolves to the executable file in `nativeLibraryDir`. Symlinks are recreated
every launch because `nativeLibraryDir` can change across app updates — which is not theoretical:
the dir name changes on reinstall (observed `~~VqyuTkq15BA2…` → `~~XSi1S8oEOQgA…`), so a
hardcoded copy of that path — in a symlink *or* in `LD_LIBRARY_PATH` — would break on update.

**ABIs.** All binaries are **aarch64 (`arm64-v8a`)**. `unison` and `unison-fsmonitor` are
**Termux** aarch64 builds (unison 2.54.0, OCaml 5.5.0). Both have the same `DT_NEEDED` set —
`libandroid-shmem.so`, `libc`, `libm`, `libdl` — with `liblog` pulled in transitively by
`libandroid-shmem` and `libc++` by the platform libs (so `ldd` shows more than `readelf -d`).
Their ELF `RUNPATH` still points at `/data/data/com.termux/files/usr/lib`, which is how you can
tell they're Termux builds; that `RUNPATH` is dead inside this app but harmless — bionic searches
`LD_LIBRARY_PATH` first. Verified 2026-07-16 on Android 16 / SDK 36: a full sync against a
`socket://` root ran clean on 2.54.0, and 2.54.0 interoperated with the existing archive and
remote without a version-mismatch or rescan.

> **Rebuilding unison requires building OCaml first.** `pkg install ocaml` does **not** work —
> OCaml sits in termux-packages' `disabled-packages/`. In Termux:
>
> ```bash
> pkg install libandroid-shmem
> # in the OCaml source tree (5.5.0 known good):
> ./configure --prefix=$PREFIX --disable-warn-error --without-afl \
>   CFLAGS="--target=aarch64-linux-android28" \
>   LDFLAGS="--target=aarch64-linux-android28 -landroid-shmem"
> make && make install
> # then build unison in its src/, and copy src/unison + src/unison-fsmonitor here
> ```
>
> `--target=…android28` is the non-obvious bit. Termux's clang defaults to
> `__ANDROID_MIN_SDK_VERSION__=24`, but configure's link probes resolve against the *device's*
> real libc (API 28+), so `getentropy`/`getlogin_r` probe as **present** while the API-24 headers
> don't **declare** them — each fails with `call to undeclared function`, a hard error since
> clang 16. Targeting 28 makes probes and headers agree. `-landroid-shmem` is required because
> OCaml 5's runtime wants POSIX shared memory, which bionic lacks; it is why `libandroid-shmem.so`
> must be packaged. Per-function `ac_cv_func_<name>=no` overrides also work but are whack-a-mole.
>
> **This pins the app to API 28**, and is why `minSdkVersion` is 28 rather than the 21 that the
> arm64-only ABI would otherwise imply. The binary imports API-28 symbols and cannot link on
> Android < 9; before the bump the manifest let it install on API 21–27, where unison then failed
> to start. If you ever rebuild against a lower `--target`, `minSdk` can drop back accordingly.

**16 KB pages — fixed.** Termux's current toolchain emits 16 KB-aligned LOAD segments by
default, so no `max-page-size` flags are needed. Verify with
`readelf -lW app/src/main/jniLibs/arm64-v8a/*.so` — every `LOAD` must show `Align 0x4000`
(16 KB) or coarser. The pre-2.54 unison shipped `0x1000` (4 KB) and was *not* usable on
16 KB-page devices (Android 15+); 2.54.0 shows `0x4000`, as do `libandroid-shmem.so` and the
NDK-built `libssh.so` (NDK r27+ aligns to 16 KB by default).

**`ssh` is OpenSSH, not Dropbear — and it has to be.** `libssh.so` is the OpenSSH **10.0p2**
client, cross-compiled for aarch64/API 28 with the NDK and statically linked against OpenSSL 3
(so its only `DT_NEEDED` are `libz`/`libdl`/`libc`, all platform libraries). Build it with
`tools/build-openssh.sh`, which is what produced the checked-in binary, bit for bit.

The app shipped Dropbear `dbclient` 2019.78 until 2026-07-21, and **every `ssh://` root was
broken**: unison 2.54 unconditionally puts OpenSSH's `-e none` (no escape character) on the ssh
command line, and Dropbear lumps `-e` in with the flags it doesn't implement —

```c
case 'F': case 'e': ... case 'V':
    print_version();
    exit(EXIT_SUCCESS);
```

— so `dbclient` printed `Dropbear v2019.78` and exited **0** without connecting, three
milliseconds before unison reported `Error: Lost connection with the server`. That is still in
Dropbear master, so upgrading Dropbear would not have helped; there is no `sshcmd`/`sshargs`
setting that suppresses `-e none` either (verified against unison 2.54.0 with a logging `ssh`
shim: the argv is `ssh -l USER HOST -e none <sshargs> unison -server __new-rpc-mode`).
Going to OpenSSH also retired `dropbearconvert` and the key-conversion step it existed for —
Dropbear 2019.78 could only read *legacy PEM RSA* keys, so anything ssh-keygen has produced by
default for years (`-----BEGIN OPENSSH PRIVATE KEY-----`, and every ed25519 key) failed to
import with `Error: Unrecognised key type`. `MainActivity.onCreate` deletes the leftovers on
launch — `.ssh/dbr_key` (a private key nothing reads any more) and the `dropbearconvert` symlink,
which `linkBinary` no longer creates and which pointed into the APK dir of whichever install
predated the switch.

Four Android portability fixes go into that build; all four are in `tools/build-openssh.sh` with
the reasoning inline. Three are compile-time (bionic's `__sentinel__` attribute vs openssh's
`defines.h`, bionic's macro-only `bzero`, and `getrrsetbyname` needing an opaque
`struct __res_state`). The fourth is a **crash**: bionic's `getpwuid()` leaves `pw_gecos` NULL and
openssh's `pwcopy()` `strlen`s it, so an unpatched build segfaults in `main` — `ssh -V` alone
reproduces it.

**Watch mode is live.** `libunison-fsmonitor.so` is packaged, symlinked as `unison-fsmonitor` by
`linkBinary`, and found by unison via `PATH=filesDir`; `UnisonService` passes `-repeat watch`.
The resulting process tree is `app → unison → unison-fsmonitor`, and `unison` stays alive for the
service's lifetime instead of exiting after one pass — which is what keeps the stderr loop in
`startProcess()` (and therefore the notification/status updates) running. **inotify works through
the MediaProvider FUSE mount**: verified 2026-07-16 on Android 16 / SDK 36 with `root =
/storage/emulated/0` — a file created under the root propagated ~2 s later with no user action,
and its deletion likewise. Only `UnisonService` watches; `SingleRunService` is still one-shot.

**Watch-descriptor budget is not a concern in practice.** inotify needs one watch per directory,
so a whole-shared-storage root is the obvious exhaustion risk. Measured on a real
`/storage/emulated/0` root (with `ignore = Path Android/data` / `Android/obb`):
**644 watches**, versus the usual 8192 `max_user_watches` — roughly 8%. Count them with
`cat /proc/<fsmonitor-pid>/fdinfo/* | grep -c '^inotify'`. Note `/proc/sys/fs/inotify/*` is
*not* readable on-device (even via `adb shell`), so the limit itself can't be confirmed there;
dropping the `Android/*` ignores would raise the count a lot.

Everything runs via `Runtime.getRuntime().exec(...)` with a hand-built environment
(`HOME`/`PATH` pointing at `filesDir`, `LD_LIBRARY_PATH` at `nativeLibraryDir`) and `filesDir`
as the working directory. This is why the binaries are invoked as `./unison` and the app's own
files (`.unison/default.prf`, `.ssh/id_key`) are named relative to `filesDir`. The flags handed
to the ssh client are the exception: `Util.sshArgs()` spells the paths out **absolutely**,
because `~` is worse than useless here — bionic synthesises a passwd entry whose `pw_dir` is
`/data`, and OpenSSH resolves `~/.ssh/…` from *that*, not from `$HOME`.

> **`LD_LIBRARY_PATH` must be `nativeLibraryDir`.** It used to point at `filesDir + "/lib"` — a
> directory that never existed, harmless only because the old 2.53.5 binary needed nothing
> outside `/system/lib64`. The 2.54.0 binary needs `libandroid-shmem.so`, which lives in
> `nativeLibraryDir`, so the stale value now fails hard and early:
> `CANNOT LINK EXECUTABLE … library "libandroid-shmem.so" not found: needed by main executable`.
> Pointing it at `nativeLibraryDir` is also the only W^X-legal option: a `.so` in `filesDir`
> couldn't be mapped `PROT_EXEC` any more than a binary there could be exec'd.

> **W^X: why the binaries live in `nativeLibraryDir`, not `filesDir`.** On **Android 10+ (API
> 29+)** with `targetSdk >= 29`, SELinux runs the app in the `untrusted_app` domain, which has
> **no execute permission on `app_data_file`**. The app's earlier design (copy the binaries
> into `getFilesDir()`, `chmod 500`, `exec("./unison")`) therefore failed with `error=13,
> Permission denied` before the binary ever loaded. Shipping them as jniLibs and exec'ing from
> `nativeLibraryDir` (via the `filesDir` symlinks) fixes this — verified on Android 16 / SDK 36:
> `unison` now execs and runs. Note `exec` of a symlink *in* `filesDir` is allowed because
> SELinux checks the resolved target's context (`nativeLibraryDir`, exec-allowed), not the
> symlink.
>
> **Linker namespaces — why `libc++.so` resolves.** The *app* process is namespace-restricted
> (`nativeloader` confines it to the public NDK libraries), but an `exec`'d process gets a fresh,
> unrestricted linker, so `unison` links `/system/lib64/libc++.so` even though it is not a public
> library and `System.loadLibrary` would refuse it. This is the same reason Termux's own binaries
> work. Verified on Android 16 / SDK 36.

> **Harmless SELinux denials — don't chase these.** Two classes appear in logcat during *normal,
> successful* syncs. Both are noise; neither needs fixing.
>
> ```
> avc: denied { link } for name="tmceaf5d…" scontext=…untrusted_app tcontext=…app_data_file tclass=file
> avc: denied { link } for name="lkceaf5d…<pid>" …
> ```
> unison uses `link()` for atomic archive replacement (`tm*`) and for lock acquisition (`lk*`), and
> `untrusted_app` may not hard-link even its *own* files. unison falls back cleanly. The proof is
> not "the sync said 0 failed" but that *subsequent* runs report `Nothing to do: replicas have not
> changed since last sync` — which is only reachable if the archive was saved **and** re-read. The
> `lk*` denial is moot anyway: both services pass `-ignorelocks`.
>
> ```
> avc: denied { search } for name="tests" tcontext=…shell_test_data_file tclass=dir
> ```
> `unison` and `unison-fsmonitor` probe `/data/local/tests` and can't reach it — cause unknown,
> effect nil. **Not** caused by this app: the identical denial fires for Termux's own unison
> (`app=com.termux.boot`), so it is inherent to unison on Android.

> **The `ashmem` "Pinning is deprecated" error is not ours either — don't chase it.**
>
> ```
> E ashmem  : Pinning is deprecated since Android Q. Please use trim or other methods.
> ```
> Tempting to blame `libandroid-shmem.so`, since it is the only bundled lib that touches ashmem
> (`/dev/ashmem`, `ashmem_create_region`, raw `ioctl`). It isn't. Measured 2026-07-16 on Android 16
> / SDK 36: the line is emitted **once at process start**, from the *app's own* pid, immediately
> after `AppCompatDelegate` init and **before any unison process exists** — and a full sync adds
> **no** further ashmem lines. The clincher is that `com.android.settings` logs the identical line
> on launch, with this app force-stopped.
>
> The tag is libcutils' `ashmem-dev.cpp`, whose `ashmem_pin_region()` on Q+ logs this once per
> process (a static guard) and rejects the call, memfd having replaced pinning. Framework startup
> code calls it in every app process; its `E` severity is the only reason it looks alarming. There
> is nothing in this app to change.

### Config flow (MainActivity.SettingsFragment)
`MainActivity` shows two preference screens, both hosted in **`res/layout/main_activity.xml`** and
both served by `SettingsFragment` — which one it inflates comes from the `prefs_res` fragment
argument (`SettingsFragment.create()`), because the import logic behind the two config keys lives
in that class and is not worth duplicating into a second fragment:
- **launch screen** (`res/xml/root_preferences.xml`) — just the `Main` category (the two run
  buttons). Below it, `main_activity.xml` renders the **log inline** (`loadLog`, refreshed from
  `onResume`), where a `Help` category with a "View log file" row used to be. `FileViewActivity`
  is still how `ControlActivity` shows the log; `MainActivity` no longer uses it.
- **Configuration** (`res/xml/config_preferences.xml`) — `config_file`, `key_file`, `start_boot`,
  reached from the gear in the action bar (`res/menu/main.xml`), pushed onto the fragment back
  stack. It is not a separate `Activity`, so the action bar is driven by hand from an
  `OnBackStackChangedListener` (`syncActionBar`): title and up-arrow follow the back stack, and
  `onPrepareOptionsMenu` hides the gear once you are already on the screen it leads to. The same
  listener hides the log, which is a *sibling* of the fragment container rather than inside it and
  would otherwise sit under the Configuration rows.

> **The preference list cannot be `wrap_content`.** `main_activity.xml` splits the list and the log
> by `layout_weight` (1:3) rather than letting the list size to its content, because androidx's
> `preference_list_fragment.xml` puts its `RecyclerView` in a `0dp`/`layout_weight=1`
> `LinearLayout`. A weighted child of an `AT_MOST` parent gets `delta = 0` and resolves to **zero
> height**, so a `wrap_content` host makes the preferences disappear entirely — a blank screen, not
> a layout glitch. This is also why hiding the log with `View.GONE` is enough to give the list the
> full screen: it is then the only weighted child.

Because the tree is split, **a given key exists on only one screen** and `findPreference` returns
null on the other — hence the `setEnabled`/`setSummary` null-guard helpers. For the same reason
`setRunEnabled` runs from `onResume`, not `onCreatePreferences`: importing a profile happens on the
Configuration screen while the launch screen sits *stopped* on the back stack, so it would
otherwise keep its run buttons disabled until the next launch. The launch-time re-import is gated
to the root screen so that opening Configuration doesn't re-import both files every visit.

The user configures two things — `config_file` (the Unison profile) and `key_file` (an OpenSSH
private key) — through **two different mechanisms**, because the Storage Access Framework proved
unreliable for the profile on some devices:
- **Profile** — chosen with a **raw `java.io.File` browser** (`browseForProfile`), a plain
  `AlertDialog` list that walks the shared-storage tree (directories first; `../` steps up, floored
  at `Environment.getExternalStorageDirectory()`). It reads via raw paths, which needs **All-files
  access** — so tapping `config_file` calls `ensureAllFilesAccess()` first and bounces to the
  grant screen if needed. This deliberately avoids SAF: the *folder* picker
  (`ACTION_OPEN_DOCUMENT_TREE`) rejects most `/sdcard` folders with "To protect your privacy,
  choose another folder", and the *single-file* picker (`ACTION_OPEN_DOCUMENT`) showed an **empty
  internal-storage root** on at least one device (a Moto Edge 30 Neo). The tapped file is copied to
  `filesDir/.unison/default.prf` (the name unison loads for the `default` profile) regardless of
  its source name, and its raw path is remembered in `config_path` so the copy is refreshed on
  every launch. **Only that one file is imported**, so profiles pulled in via unison
  `include <name>` directives are *not* supported — a single self-contained `default.prf` is
  expected. Files a previous *folder*-style import left behind (tracked in the `config_files` set)
  are cleared first so they don't linger; a failed read leaves the previous copy in place.
- **Key** — still chosen through the **SAF single-file picker** (`ACTION_OPEN_DOCUMENT`), read via
  `ContentResolver`. The bundled `ssh` is OpenSSH, so the file is used **verbatim** — no format
  conversion — but it is still streamed to `.ssh/id_key.new` and only renamed over `.ssh/id_key`
  once `keyProblem()` passes, so a re-import of the wrong file can't destroy a working key. The
  copy is written **0600**: OpenSSH refuses a private key that anyone else can read.
  `keyProblem()` rejects a file with no `PRIVATE KEY-----` armour, and — because `-o BatchMode=yes`
  means ssh can never prompt and there is no tty to prompt on — a **passphrase-protected** key.
  That last check has to look *inside* the OPENSSH format, whose armour says nothing about
  encryption: base64-decode the blob and read the length-prefixed cipher name after the
  `openssh-key-v1\0` magic, which is `none` exactly when there is no passphrase. (PEM keys say so
  in the clear: `Proc-Type: 4,ENCRYPTED`.) The picked URI gets a **persistable read grant**
  (`takePersistableUriPermission`) and its URI + display name are stored (`key_uri`/`key_name`),
  so the copy is refreshed on every launch (surviving reboots). Irrelevant for `socket://` roots,
  which use no ssh.

Both preference summaries show the chosen file names (`config_name`/`key_name`). Run buttons are
only enabled once `.unison/default.prf` is present. See `sample.prf` for the expected profile
format.

**The mid-sync hang: an stdout-pipe deadlock (NOT a FUSE stall).** Long syncs to a
`/storage/emulated/0` local root would freeze mid-transfer — the process staying alive, no
"Lost connection" line to trip the reconnect logic. This was **originally misdiagnosed as a
MediaProvider FUSE write-stall** and worked around by rebasing the root to app-private storage
(the `rebaseSharedRoots` rewrite, since removed — see below). The real cause is in *this app*:
`startProcess()` reads only
the child's **stderr** (`proc.getErrorStream()`) and never drained its **stdout**. unison writes
its progress meter to stdout; once ~64 KiB accumulates in the unread pipe, unison's `write()`
blocks forever, and because unison is single-threaded it then stops reading its socket too — so
the phone's TCP rx-queue fills (~1 MB) and the whole sync wedges. The earlier "freezes at a
64 KiB boundary" was the **pipe buffer filling**, not a FUSE block size; the filling rx-queue
was a *symptom* of unison being blocked, not the cause. A short sync finishes before the pipe
fills, which is why the old A/B test (fast app-private root "worked", slow shared root "hung")
looked like a storage-path problem.

**Fix (`Util.drain`, both services).** After `exec`, `SingleRunService`/`UnisonService` spawn a
daemon thread that reads and discards `proc.getInputStream()` (stdout) to EOF, so the pipe can
never fill. Verified end-to-end 2026-07-15 with an unmodified `root = /storage/emulated/0`:
5.95 GiB out (local→remote) then 2.64 GiB *in* (remote→local, the exact sustained-write
direction the FUSE theory blamed) both completed with no stall — so **the FUSE daemon handles
shared-storage roots fine in both directions**, and `rebaseSharedRoots` is *not* needed for
correctness.

**Shared-storage roots run as-is.** unison reads/writes the sync roots by raw path, and a local
root like `root = /storage/emulated/0` is now left untouched — unison writes it directly through
the MediaProvider FUSE daemon, which works fine in both directions (verified above) with the
stdout deadlock fixed. Earlier builds rewrote such roots to app-private storage
(`SettingsFragment.rebaseSharedRoots` → `getExternalFilesDir(null)/sync` or `getFilesDir()/sync`)
to dodge the presumed FUSE stall; **that was removed** once the real cause (the stdout pipe) was
found, because app-private storage is *worse* for a sync app — **wiped on uninstall**, and not
browsable by other apps on ROMs where `getExternalFilesDir()` returns null. A root inside
*another* app's sandbox (e.g. Termux's `/data/data/com.termux/files/home/...`) was never reachable
and still isn't. SAF is still used only to *import* the profile/key (no permission needed for
that); only the sync roots need raw-path access.

**Storage permission.** Because unison writes a raw shared-storage root, the app needs All-files
access: `MANAGE_EXTERNAL_STORAGE` in the manifest, gated at run time by `hasAllFilesAccess()` /
`ensureAllFilesAccess()` (`SettingsFragment`). The two run buttons call `ensureAllFilesAccess()`
and, if it isn't granted yet, bounce the user to the per-app All-files-access settings screen
(`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`, falling back to the global list) instead of
starting the sync. Below Android 11 there's no such permission (legacy storage), so the gate
treats access as available. Writing to shared storage without it fails with `EACCES` before FUSE
is even reached. (The legacy `READ/WRITE_EXTERNAL_STORAGE` are not used.)

> **Archive-consistency gotcha.** unison keys its archive/fingerprint state (`.unison/ar*`,
> `fp*`) by the canonical **root paths**. Changing a root path starts a fresh archive pair, and if
> you delete one side's archive by hand, unison aborts with "inconsistent state … archive is
> missing on some hosts" until the *other* side's matching archive is deleted too (or it's run once
> with `-ignorearchives`). Delete both halves to force a clean first-sync.

### Two run modes (both are `Service`s that exec unison)
Both exec `./unison default -batch ...` — the `default` positional arg names the profile so
unison loads `.unison/default.prf`. This is **required**: older unison auto-loaded `default.prf`
when invoked with no profile name, but the current Termux unison (2.54.0) only does so with *no
arguments at all*; passing option flags (`-batch`, `-sshargs`, …) without a profile name made it
print `Usage: unison [options]` and exit. Keep the profile name in both invocation arrays.

Both also pass `-sshargs Util.sshArgs(filesDir)`, which is where the ssh client's key,
`BatchMode`, and `known_hosts` settings live. **A `sshargs` line in the user's profile is
silently ignored** — `sshargs` is a plain string preference and the command line is applied
last, so the app's value wins outright (verified with a logging `ssh` shim: a profile
`sshargs = -C` never reached the command line). `sample.prf` says so; a non-standard port
therefore has to go in the root URI, which unison 2.54 accepts as
`ssh://user@host:port//path`.
- **`SingleRunService`** — one-shot sync. Runs `unison default -batch ...` once, streams output,
  then `stopSelf()`. Bound by `MainActivity` ("Start Unison", which streams the output into its own
  log view) and still by `ServiceOutputActivity` (`ControlActivity`'s "Status" row, and the
  service's own notification).

  > **`onBind` is the trigger, not `onStartCommand`.** `SingleRunService.onBind()` is what calls
  > `startForeground` and spawns the thread that runs unison; `onStartCommand` does nothing. So
  > `bindService(..., BIND_AUTO_CREATE)` *is* "run now", and **`onBind` fires once per service
  > instance** — a second bind to a live instance gets the cached `IBinder` back without running
  > anything. A client must therefore **unbind when the run ends**, or the next request silently
  > does nothing: the spent instance stays alive (a bound-only service ignores its own `stopSelf`),
  > so no new instance — and no new sync — is ever created. That end is signalled by the
  > `binder.broadcastStatus()` the worker thread fires after `startProcess()` returns; `MainActivity`
  > unbinds on it (`releaseRun`). Verified by counting `Contacting server` lines in `unison.log`
  > across two consecutive taps: 11 → 12 → 13.
- **`UnisonService`** — persistent background sync. Runs as a `startForeground` service with a
  status notification, and is `START_STICKY`. Supports pause/resume (SIGSTOP/SIGCONT via
  `kill`), and auto-reconnect on lost connection. Adds **`-repeat watch`**, so one process serves
  many sync passes and lives as long as the service; `START_STICKY` and the reconnect logic cover
  process death and connectivity loss respectively. **Teardown must reap `proc`:** `quit()` only
  runs from `ControlActivity`'s stop button, so `onDestroy()` calls it too — otherwise any other
  teardown (`stopService`, a system kill) orphans a `-repeat watch` unison that syncs forever with
  no service to control it, and `START_STICKY` then starts a *second* one beside it. Destroying
  unison is enough to take `unison-fsmonitor` with it (its stdin closes).

`MainActivity` checks `Util.isServiceRunning(UnisonService.class)` at startup and, if the
background service is already live, routes straight to `ControlActivity` instead of the
settings screen.

### Output/status plumbing
All the unison output the app *acts on* arrives on the process **stderr** stream, read
line-by-line in `startProcess()`. unison also writes a progress meter to **stdout**, which the
app doesn't parse but **must still drain** — `startProcess()` calls `Util.drain(proc.getInputStream())`
to read and discard it on a daemon thread. Skipping that lets the 64 KiB stdout pipe fill and
deadlocks unison mid-sync (see the stdout-pipe-deadlock note above). Two channels fan out the
stderr lines to bound activities via `OutputServiceBinder` / `OutputServiceListener`:
- `broadcastUpdate(line)` — appends raw output to a shared `StringBuffer`, drives the
  live text views (`ServiceOutputActivity`, and `MainActivity`'s inline log during a single run).
- `broadcastStatus()` — signals a status change (icon/state), consumed by `ControlActivity` for
  `UnisonService`, and by `MainActivity` for `SingleRunService`, where it fires exactly once to
  mean *the run is over* (see the `onBind` note above).

> **The inline log shows `logPrefix` + the buffer during a run, not the file.** `startProcess`
> writes every line to `unison.log` **and** broadcasts it, so re-reading the file mid-run would
> double each line. `MainActivity` snapshots the file *before* binding (`logPrefix`) and appends the
> buffer to it, which needs no locking against the writer. The buffer is not a perfect substitute
> for the file: `Util.openLog`'s `---- unison started ----` header is written but never broadcast,
> which is why `onStatusChange` re-reads the file once the run ends.

`UnisonService.processEvent()` is the heart of status handling: it matches each stderr line
against the `statusMsg` substring map (Connected / Looking for changes / Nothing to do /
Fatal error / Lost connection, etc.) plus two regexes (`rootPattern`, `filePattern`) to
derive the current state, update the notification small-icon (`res/drawable/{good,wait,
sync1,warning,error,disconnected}.png`), and push per-file changes onto `recentChanges`
(shown by `RecentFilesActivity`). Because state is inferred from parsing English log strings,
changes to unison's output wording will silently break status detection.

> **Two things gate that icon ever being seen — both were broken.** The notification is the only
> place the sync status is displayed, and on a modern device it showed *nothing at all*. Diagnosed
> and fixed 2026-07-16 on Android 16 / SDK 36.
>
> 1. **`POST_NOTIFICATIONS` must be declared *and* requested.** It is a runtime permission on
>    Android 13+ (API 33). The manifest didn't list it and nothing asked for it, so every
>    `notify()` was **enqueued and silently dropped** — the service ran on with no visible sign.
>    The tell is in `dumpsys notification --noredact`: `AggregatedStats{key='org.simeon.unison',
>    numEnqueuedByApp=81, numPostedByApp=0}`. `MainActivity.ensureNotificationPermission()` now
>    requests it. Note you **cannot** work around this with
>    `cmd appops set … POST_NOTIFICATION allow`: the *Uid mode* stays `ignore` because it is
>    derived from the (undeclared) permission, and it overrides the package-level mode.
> 2. **The channel must be `IMPORTANCE_DEFAULT`, not `IMPORTANCE_LOW`.** `LOW` makes the
>    notification *silent*, and since Android 11 silent notifications are kept **out of the status
>    bar** — they only appear in the shade's "Silent" group. That alone made all six status
>    drawables invisible. A channel's importance is **locked once created**, so raising it required
>    a new id (`unison_sync` → **`unison_sync_v2`**, old one deleted); editing the importance in
>    place would have been a no-op on existing installs. The channel clears sound/vibration
>    instead, because `processEvent()` re-notifies on *every* status change and `DEFAULT` would
>    otherwise chime each time.
>
> Verify with a real screenshot (`adb exec-out screencap -p`), not a green build: `wait.png` is a
> cloud-with-clock glyph that appears next to the clock. `dumpsys` proving a `NotificationRecord`
> exists is **not** sufficient — with `IMPORTANCE_LOW` the record is posted and the status bar
> still stays empty. Beware the `⊙` USB-debugging icon sitting next to it; it is not this app's.
> Foreground-service notifications are also deferred ~10 s on Android 12+, so wait before judging.

### Reconnection (UnisonService)
On a "Lost connection" line and if `auto_restart` is set, a `Timer` retries `reconnect()`
(initial 1s, then every 10s), which only actually restarts unison once
`Util.networkConnected()` is true. A registered `NetworkReceiver`
(`CONNECTIVITY_ACTION`) also kicks the retry timer when connectivity returns.
`BootCompletedReceiver` can auto-start the background service on device boot when
`start_boot` is enabled.

> **Idle `ssh` connections die when the phone sleeps — Doze, not the network.** `-repeat watch`
> keeps one ssh connection open across sync passes, idle most of the time, and that is what gets
> killed. In `unison.log`, **12 of 12** occurrences of
>
> ```
> Read from remote host 192.168.178.4: Software caused connection abort
> client_loop: send disconnect: Broken pipe
> Error: Lost connection with the server
> ```
>
> were immediately preceded by `Nothing to do: replicas have not changed since last sync.` — never
> by a `[BGN]`/`Copying` line. `ECONNABORTED` on the *read* means the socket was destroyed locally,
> which is what light doze does after suspending a non-exempt app's network (`mInactiveTimeout=+15s`
> on the Moto Edge 30 Neo). Two reconnects landing on `ssh: connect to host …: Network is
> unreachable` and succeeding **1 s later** confirm the phone, not the server, was away. The gaps
> between drop and recovery were 18–150 min against a 10 s retry interval, because `java.util.Timer`
> does not fire in deep sleep.
>
> Two things address it, both added 2026-07-23. `MainActivity.ensureUnrestrictedBattery()` asks for
> the Doze exemption (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, falling back to
> `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`) before `run_background` starts the service; it is
> **advisory** — the result callback starts the sync whatever the user answers — so it must not be
> modelled on `ensureAllFilesAccess()`, which aborts. `UnisonService.acquireLocks()` takes a partial
> wake lock for the service's lifetime, released in `onDestroy` beside the receiver unregister. That
> stops the CPU deep-sleeping while a background sync runs, which costs battery; gate it on a
> preference if that ever matters more than the reconnects.
>
> **Do not expect anything from the Wi-Fi lock.** `WIFI_MODE_FULL_HIGH_PERF` is deprecated as of
> API 34 and the framework refiles it as `WIFI_MODE_FULL_LOW_LATENCY`, which is only *active* while
> the holder is foreground with the screen on — never, for a background service. Verified on
> Android 16: `dumpsys wifi` reports `WifiLock{unison:sync type=4 …}` under `0 full high perf, 2
> full low latency`, with `isFg=false, isFgExempt=false, isScreenExempt=false`. It is kept only for
> API 28–33.
>
> Verify the whole thing with `dumpsys power | grep unison` (expect
> `PARTIAL_WAKE_LOCK 'unison:sync'`) and `dumpsys deviceidle whitelist | grep unison` (expect
> `user,org.simeon.unison,<uid>`).

> **`NetworkReceiver` registers in `onCreate`, not `onStartCommand`.** `onStartCommand` is not a
> once-per-instance callback: it runs once per `startService()` — `MainActivity`, `ControlActivity`
> and `BootCompletedReceiver` all call it — and again on every `START_STICKY` restart. Registering
> there stacked up one receiver per start on a single service instance and leaked all of them at
> teardown (`IntentReceiverLeaked … Are you missing a call to unregisterReceiver()?`). The
> duplicates were the worse half: each connectivity change ran `onReceive` once *per* registration,
> and every call does `reconnectTimer.cancel()` then installs a fresh `Timer`, so the reconnect
> timer got torn down and replaced N times over. `onCreate`/`onDestroy` is the one pairing a
> `Service` gets exactly once per instance, so registration lives there and `onDestroy`
> unregisters alongside the `quit()` that reaps unison. Reproduce a regression with
> `am start-foreground-service -n org.simeon.unison/.UnisonService` three times, then
> `am stopservice`, and grep logcat for `has leaked IntentReceiver` — 6 lines before the fix, 0
> after. (Registering `CONNECTIVITY_ACTION` needs no `RECEIVER_(NOT_)EXPORTED` flag despite
> `targetSdk` 34: the API-34 rule exempts receivers that only listen for protected system
> broadcasts.)

## Gotchas specific to this codebase

- Only non-interactive `-batch` unison mode is supported; unison is always invoked with
  `-perms 0 -dontchmod` because Android external storage lacks POSIX perms/symlinks.
- `Util.getProcessPid()` reads the private `pid` field of `java.lang.Process` via reflection
  — a documented hack, needed for the pause/resume SIGSTOP/SIGCONT feature.
- Preference keys are the contract between UI and logic, matched by string in the activities. They
  are spread over three XML files: `res/xml/root_preferences.xml` (`run_once`, `run_background`),
  `res/xml/config_preferences.xml` (`config_file`, `key_file`, `start_boot`) and
  `res/xml/control.xml` (`auto_restart`, `log`, plus the service controls) — the last being
  `ControlActivity`'s screen, which has its own `SettingsFragment` and is now the only user of the
  `settings_activity.xml` layout. `log` is a *preference* only there; `MainActivity` renders the
  log itself. The app no longer links out to the author's e-mail or the GitHub page from anywhere,
  so there is no `R.string.email`/`R.string.website`.
- `todo.md` tracks the author's known issues (safer service code, profile reload on restart,
  better status messages); worth consulting before larger refactors.
