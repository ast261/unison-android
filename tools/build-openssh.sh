#!/bin/bash
#
# Builds the OpenSSH client that ships as app/src/main/jniLibs/arm64-v8a/libssh.so.
#
# The binary is the *client only* (make ssh), cross-compiled for aarch64/API 28 with the
# NDK and statically linked against OpenSSL, so it needs nothing on the device beyond
# libc/libdl/libz. Three Android portability fixes are applied inline below; each one is a
# hard build failure or an immediate crash without it, and each is explained where applied.
#
# Usage: tools/build-openssh.sh [/path/to/openssh-X.Yp Z source dir]
#
# Prerequisites:
#   - NDK 29 (any recent NDK will do; r27+ defaults to 16 KB-aligned LOAD segments, which
#     Android 15+ devices with 16 KB pages require -- verify with `readelf -lW`)
#   - a prebuilt OpenSSL 3 for arm64-v8a with headers and libcrypto.a. The Qt android_openssl
#     bundle that ships in the Android SDK has one; override SSLSRC for anything else.
set -eu

NDK=${NDK:-$HOME/Android/Sdk/ndk/29.0.14206865}
SSLSRC=${SSLSRC:-$HOME/Android/Sdk/android_openssl/ssl_3}
API=28
TARGET=aarch64-linux-android
SRC=${1:-$PWD/openssh}
OUT=$(cd "$(dirname "$0")/.." && pwd)/app/src/main/jniLibs/arm64-v8a/libssh.so

TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# An OpenSSL root holding only the static library, so -lcrypto cannot pick the shared one
# (which would leave the binary needing a libcrypto*.so we would then have to package too).
mkdir -p "$WORK/ssl/lib"
cp -r "$SSLSRC/include" "$WORK/ssl/include"
cp "$SSLSRC/arm64-v8a/libcrypto.a" "$WORK/ssl/lib/"

# bionic declares execle() with __attribute__((__sentinel__(1))), but openssh's defines.h
# #defines __sentinel__ away everywhere except OpenBSD -- turning that into __attribute__(((1)))
# and making <unistd.h> itself unparseable. clang does have the attribute, so just claim it.
#
# bionic also has no bzero() symbol: <strings.h> #defines it to a static inline. That breaks
# openssh from both ends -- the macro mangles openbsd-compat's own bzero() *definition*, and
# explicit_bzero.c takes bzero's *address*, which a macro doesn't have. Include the header once
# and drop the macro, so openssh's own bzero() is the one everything sees.
cat > "$WORK/android-fixes.h" <<'EOF'
#include <strings.h>
#undef bzero
EOF

cd "$SRC"
make distclean >/dev/null 2>&1 || true

# getrrsetbyname() is only used for SSHFP host keys in DNS (VerifyHostKeyDNS, off by default).
# The OpenBSD implementation reaches into struct __res_state, which bionic keeps opaque, so it
# cannot be compiled at all -- fail the lookup cleanly instead.
cat > openbsd-compat/getrrsetbyname.c <<'EOF'
#include "includes.h"
#if !defined (HAVE_GETRRSETBYNAME) && !defined (HAVE_LDNS)
#include "getrrsetbyname.h"

int
getrrsetbyname(const char *hostname, unsigned int rdclass,
    unsigned int rdtype, unsigned int flags, struct rrsetinfo **res)
{
	(void)hostname; (void)rdclass; (void)rdtype; (void)flags;
	*res = NULL;
	return ERRSET_FAIL;	/* no SSHFP support on Android */
}

void
freerrset(struct rrsetinfo *rrset)
{
	(void)rrset;
}
#endif
EOF

# bionic's getpwuid() leaves pw_gecos NULL, so pwcopy() strlen(NULL)s and the client segfaults
# before main() has done anything -- "ssh -V" alone is enough to reproduce it.
python3 - <<'EOF'
import sys
s = open('misc.c').read()
for f in ('pw_gecos', 'pw_class', 'pw_dir', 'pw_shell'):
    old, new = 'xstrdup(pw->%s);' % f, 'xstrdup(pw->%s == NULL ? "" : pw->%s);' % (f, f)
    if old in s:
        s = s.replace(old, new)
    elif new not in s:
        sys.exit('pwcopy: no %s assignment to guard' % f)
open('misc.c', 'w').write(s)
EOF

export CC=$TC/bin/${TARGET}${API}-clang
export AR=$TC/bin/llvm-ar
export RANLIB=$TC/bin/llvm-ranlib
export CPPFLAGS="-I$WORK/ssl/include -DHAVE_ATTRIBUTE__SENTINEL__=1 -include $WORK/android-fixes.h"
export LDFLAGS="-L$WORK/ssl/lib"

./configure \
  --host=$TARGET \
  --with-ssl-dir="$WORK/ssl" \
  --without-openssl-header-check \
  --without-pam \
  --without-selinux \
  --without-kerberos5 \
  --without-libedit \
  --without-security-key-builtin \
  --disable-utmp --disable-wtmp --disable-lastlog \
  --disable-strip \
  --sysconfdir=/system/etc/ssh

make ssh -j"$(nproc)"
"$TC/bin/llvm-strip" -o "$OUT" ssh
echo "wrote $OUT"
readelf -lW "$OUT" | awk '/LOAD/ {print "LOAD align " $NF}'
readelf -dW "$OUT" | grep NEEDED
