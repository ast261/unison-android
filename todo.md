* BLOCKER: exec from filesDir is denied on Android 10+ (targetSdk 34, W^X / SELinux
  untrusted_app) — ship unison/ssh/dropbearconvert as native libs (lib/arm64-v8a/libunison.so)
  and exec from nativeLibraryDir. See CLAUDE.md.
* BLOCKER: unison binary LOAD segments are only 4 KB-aligned — relink with
  -Wl,-z,max-page-size=16384 for 16 KB-page (Android 15+) devices. See CLAUDE.md.
* more intelligent reconnection (depending on whether client or remote network is down)
* override status output with more suitable messages (and signify reconnection attempts)
* update profile config on (menu-based) restart
* safer code (especially services)
* general refactoring
