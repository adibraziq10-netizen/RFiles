# RFiles

A lightweight Android file manager with a Rust-powered filesystem core and a native Android interface.

## Architecture

- **Jetpack Compose / Kotlin:** screens, UI state, SAF integration, thumbnails, ZIP workflows, and Android intents. Search filtering, relevance ranking, and sorting live in the independently tested `FileSearchEngine`.
- **FileSystemRepository:** Kotlin boundary for filesystem-backed operations and decoding Rust results.
- **Rust + JNI:** native directory enumeration, bounded recursive scans, metadata collection, and basic filesystem operations (create, read, write, rename, copy, move, delete).
- **Storage Access Framework:** user-selected folders are accessed through persisted document-tree URI grants. Provider capabilities vary by device and provider.

## Current behavior and limits

- Recursive search is bounded to 50,000 entries per selected filesystem root. The UI reports when that limit is reached.
- Search results are cached for up to two recently searched roots; refresh clears the cache.
- ZIP creation and extraction are supported. RAR and 7z extraction are not implemented.
- Copy/move between filesystem paths and SAF document providers is not implemented yet.
- SAF copy/move depends on provider support.
- The debug APK is built by GitHub Actions. CI success does not replace testing on physical Android devices.

## Build

The GitHub Actions workflow formats Rust code, runs Rust tests and Clippy, builds Rust libraries for ARM64 and ARMv7, runs JVM archive tests and Android Lint, and assembles debug and minified release APK variants. The release variant is built for validation; the downloadable CI artifact remains the debug APK.
