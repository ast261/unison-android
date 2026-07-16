* DONE: exec-from-filesDir W^X blocker fixed — binaries ship as jniLibs and are exec'd from
  nativeLibraryDir via filesDir symlinks (verified on Android 16). See CLAUDE.md.
* DONE: 16 KB-page (Android 15+) blocker fixed — the unison 2.54.0 / OCaml 5.5.0 build is
  16 KB-aligned (LOAD Align 0x4000); Termux's current toolchain does this by default, so no
  max-page-size flags were needed. See CLAUDE.md.
* DONE: watch mode re-enabled — unison-fsmonitor is built, packaged, symlinked, and
  UnisonService passes -repeat watch (verified on Android 16). See CLAUDE.md.
* more intelligent reconnection (depending on whether client or remote network is down)
* override status output with more suitable messages (and signify reconnection attempts)
* update profile config on (menu-based) restart
* safer code (especially services)
* general refactoring
