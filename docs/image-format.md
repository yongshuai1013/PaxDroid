# Guest firmware format (verified 2026-12-11)

Target guest: stock Nexus S ("soju"/crespo) Android 2.3.6
GRK39F factory package, user-supplied at import time.
The app bundles no firmware; this file records the container
shape the importer accepts, verified by static inspection of
the official package (sha256
8e2837843881e0848d8307f01eaefb1489762e6eeda36f62812447277d0eb638).

## Container layers

1. Outer zip `soju-grk39f-factory-*.zip` containing
   `soju-grk39f/image-soju-grk39f.zip`, radio and bootloader
   images (unused), and flash scripts (never executed).
2. Inner `image-soju-grk39f.zip` containing:
   - `boot.img` — Android bootimg (page 4096), kernel +
     gzip cpio ramdisk with `init.rc`, `init.herring.rc`,
     `default.prop`. Only the ramdisk text files are used
     (service list reference, default properties).
   - `system.img` — Android sparse image (magic 0xed26ff3a,
     4096-byte blocks, 131072 output blocks = 512 MiB),
     expanding to an **ext4** filesystem (magic 0xef53 at
     offset 1080). Not yaffs2. The ext4 root is the guest
     `/system` contents directly (`bin/`, `lib/`, `app/`,
     `framework/`, `build.prop`, ...).
   - `userdata.img` — sparse, unused; guest `/data` starts
     as an empty host-created tree.
   - `recovery.img`, `android-info.txt` — unused.

## Key guest files (sizes from the verified package)

- `system/bin/servicemanager` 9940 B
- `system/bin/surfaceflinger` 5456 B
- `system/bin/app_process` 5720 B
- `system/bin/linker` 39416 B
- `system/lib/libbinder.so` 145448 B
- `system/lib/libsurfaceflinger.so` 184552 B
- `system/lib/hw/gralloc.default.so` 10112 B
- `system/build.prop` — GRK39F, sdk 10, armeabi-v7a,
  ro.sf.lcd_density=240

Note: stock 2.3 `init.rc` has no surfaceflinger service
(SF historically ran inside system_server); stage 1 starts
the standalone `/system/bin/surfaceflinger` binary directly
to prove binder registration. bootanimation is never run.
