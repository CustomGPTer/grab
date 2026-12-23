# WebP libraries for 16 KB memory pages

libwebp 1.6.0 (BSD licence, see `LICENSE-libwebp.txt`), the same version ffmpeg's archive in youtubedl-android
0.18.1 carries, rebuilt with the segment alignment that Android phones with 16 KB memory pages need. The Gradle
task `patchFfmpeg` puts them into that archive at build time. `build.sh` makes them again from source.

When youtubedl-android is updated, check whether its own copies are aligned to 0x4000 (`readelf -lW`). If they
are, delete this folder and the task.
