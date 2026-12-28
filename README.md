# RFiles

A lightweight Android file manager with a Rust-powered core and a native Android interface.

## Stack
- Rust for filtering, sorting, and search logic
- Kotlin + Jetpack Compose for Android UI and Storage Access Framework integration
- JNI for the Rust bridge

## Build
The GitHub Actions workflow builds native Rust libraries for Android ABIs and assembles a debug APK.
