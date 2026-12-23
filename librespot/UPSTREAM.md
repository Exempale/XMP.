Vendored from https://github.com/capullo-tech/lib-librespot-android
Commit: 0b87c7271883b24a77d19a936af3baaaafe47952
License: Apache-2.0 (see LICENSE)
XMP uses the upstream Android library's authenticated playback and encrypted cache.

Local changes: separate cache handles for concurrent playback/download, retain exact CDN size and support partial final chunks, and expose encrypted-cache verification and eviction.
