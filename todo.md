* DONE: exec-from-filesDir W^X blocker fixed — binaries ship as jniLibs and are exec'd from
  nativeLibraryDir via filesDir symlinks (verified on Android 16). See CLAUDE.md.
* BLOCKER: unison binary LOAD segments are only 4 KB-aligned — relink with
  -Wl,-z,max-page-size=16384 for 16 KB-page (Android 15+) devices. See CLAUDE.md.
* more intelligent reconnection (depending on whether client or remote network is down)
* override status output with more suitable messages (and signify reconnection attempts)
* update profile config on (menu-based) restart
* safer code (especially services)
* general refactoring
