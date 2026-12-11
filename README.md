# PaxDroid

Run an ARM32 Android guest system on an ARM64 phone by translating its
individual processes — there is no guest kernel. The translator is a
modified QEMU (linux-user, `arm-linux-user` target), following the
approach of the SENSES emulator by Istratii-tech.

Status: stage 2. Stage 0 (translator spike, ARM32 busybox + hello on
real hardware) passed. Stage 1 (importer + property + binderd +
servicemanager/SurfaceFlinger registration) passed on real hardware
(0.2.3-stage1). Stage 2 extends orchestration to keystore, installd,
netd, mediaserver and zygote -> system_server -> desktop, with a
true-pixel framebuffer preview (fb0 backing file polled and shown
as-is, no decoration). Stage 1 adds the firmware importer (stock
Android 2.3 factory package, sparse+ext4 system image unpacked and
adapted on device; see `docs/image-format.md`), a host property
service (classic property_service socket + Gingerbread prop area
file), a from-scratch userspace binder daemon speaking the shim
wire protocol in `qemu/src/binder_proto.h` (context-manager
registration + transaction routing subset), and host orchestration
that starts servicemanager then SurfaceFlinger under translation.
Stage 1 criterion: servicemanager stays alive and SurfaceFlinger
registers with it (addService transaction completes).

## Import-only: no guest firmware bundled

This app ships **no guest system image**. The intended design is an
import function only: the user supplies their own firmware file, and
the app unpacks and adapts ("tames") it on the device. The import
target is a stock (factory) Android 2.3 firmware package; emulator
images are only a fallback. No firmware is distributed with this
project and no download links are provided.

The ARM32 busybox and hello binaries inside the stage-0 APK are test
fixtures built from source in CI. They are not a guest system image.

No custom boot icon, boot animation, or overlay decoration is added
anywhere — shell UI and later guest display stay raw so what is on
screen remains directly judgeable (lesson from PaxVM, where the boot
animation masked whether the desktop had actually come up).

## Boot approach references

How the guest gets started follows the two proven designs in this
family, to be detailed in the stage-1 design:

- **SENSES**: QEMU user-mode translation layer (above) plus firmware
  import with on-device tree adaptation.
- **AEmulator (AE)**: the host plays init — it reads the guest
  `init.rc` service list and starts services in a fixed order
  (servicemanager → SurfaceFlinger → … → zygote last),
  bootanimation is not run, and vold is stubbed by the host.

## Layout

- `qemu/patches/`, `qemu/src/` — the translation layer: QEMU 8.2.4
  plus the SENSES patch set (99 patches, 43 added files), used
  verbatim. See provenance below.
- `ci/build-qemu.sh` — our own CI build script: Alpine 3.20 aarch64
  chroot, musl static build of `qemu-arm` on an arm64 runner.
- `ci/build-fixtures.sh` — builds the ARM32 static busybox + hello
  test fixtures from source (musl cross toolchain).
- `ci/build-apk.sh` — packages the minimal shell APK (debug-signed
  for stage 0) with `libqemu.so` in `lib/arm64-v8a/`.
- `app/` — shell: firmware import (SAF picker), stage-1 start/stop,
  log view/copy; `Importer.java` (zip/sparse/ext4/cpio unpack +
  tree adaptation), `PropertyStore.java` (property store + prop
  area writer).
- `native/binderd.c` — userspace binder daemon, written from
  scratch against the shim wire protocol; static aarch64 binary
  shipped as `libbinderd.so`.
- `docs/image-format.md` — verified stock firmware container shape.
- `fixtures/hello.c` — ARM32 hello test program source.

## Provenance and licensing

- This project as a whole: **GPL-3.0-or-later** (see `LICENSE`).
- Translation layer (`qemu/patches/`, `qemu/src/`): taken verbatim
  from the SENSES project by Istratii-tech
  (https://github.com/Istratii-tech/Senses), which publishes its
  modified QEMU under **GPL-2.0-or-later** (see
  `qemu/COPYING-GPL-2.0`). QEMU itself is GPL-2.0-or-later with some
  LGPL-2.1 parts; the static binary also links GLib/gettext
  (LGPL-2.1), musl (MIT) and zlib. The corresponding license texts
  are in `licenses/`. CI emits a `BUILD-MANIFEST.txt` recording the
  exact inputs (QEMU 8.2.4 tarball sha256, Alpine rootfs, package
  versions, patch hashes) so the distributed binary's corresponding
  source is this repository plus the pinned QEMU release.
- busybox (test fixture): GPL-2.0, built from the pinned upstream
  tarball in CI; source at https://busybox.net.

Android is a trademark of Google LLC. This project is independent and
not affiliated with, endorsed by, or sponsored by Google, QEMU, or
Istratii-tech.

## Signing

APKs are signed with the fixed PaxDroid project key (CN=yongshuai,
RSA 4096, valid to ~2076), supplied to CI via GitHub Actions
secrets; the build fails rather than falling back to a debug key.
Certificate SHA-256 fingerprint:

`F6:12:D5:71:B4:57:AB:E6:41:ED:CD:61:A2:2C:17:22:BE:60:25:C7:3F:2E:6D:2B:AE:72:D5:93:AB:66:F4:DD`

Every release from 0.2.1-stage1 on uses this key, so new builds
install over old ones. Builds up to 0.2.0-stage1 used a throwaway
debug key: uninstall that once before installing 0.2.1-stage1.

## Status lamp

A small dot in the bottom control bar, right of the PaxDroid
app name at its center. Red = guest not running
or failed, yellow = starting, green = guest boot criteria met.
Stage 2 criteria: boot_completed property seen, a nonzero
framebuffer frame (fbPx > 10000), and zygote still alive. The
lamp is bound to the real criteria and drops back to red if a
guest process exits.

Layout (SENSES-shaped, written from scratch): guest frame
fills the screen, small status line top-left, bottom control
bar (Log | PaxDroid + lamp | Full; tapping the center
name/icon pops the menu panel up), expandable panel above it
with the real actions only (firmware import, start, stop,
copy log, fullscreen toggle). Log view toggles from the bar
and auto-shows on failure. No unimplemented buttons.

## Guest log and /sys skeleton (0.3.5)

Guest log buffers are plain files at guest/dev/log/{main,system,
radio,events} (qemu forces O_APPEND on /dev/log/*); the shell
tail-parses main/system logger_entry records into the app log as
glog/... lines. Writable /sys power/led nodes from stock init.rc
are seeded as plain files. GUEST_KILL_LOG / GUEST_EXIT_LOG
journals are dumped after the stage 2 judgement so a SIGKILL
death (zygote rc=137 in the 0.3.4 field) leaves evidence.

## SetupWizard parked (0.3.6)

Stock soju SetupWizard.apk also declares MAIN+HOME; on fresh
userdata HOME resolves to the wizard instead of Launcher2 and
the guest stops at lockscreen with no desktop (same image in
SENSES: lockscreen shows, no desktop). Import taming and every
stage 2 start park system/app/SetupWizard.{apk,odex} by rename
to .parked (nothing deleted, reversible), so HOME goes straight
to Launcher2. Already-imported trees are tamed at start, no
re-import needed. Stage 2 green criteria unchanged:
boot_completed + fb non-zero pixels > 10000 + zygote alive.

## SENSES-shaped panel refinement (0.3.7)

Layout close to the SENSES shape, written from scratch (no
assets, branding, or font files): black guest surface, small
status line top-left, bottom bar with back glyph, center
PaxDroid name with the lamp dot at its right, home glyph;
tapping the center pops a dark rounded bottom sheet with a
drag handle, a Firmware row with purple Firmware action, and
a grid of dark-gray rounded buttons with colored labels
(Start green, Stop red, Logs orange, Copy log, Fullscreen).
Only implemented actions appear; Power/Install APK/Reset/
Settings are not shown until they are real.
