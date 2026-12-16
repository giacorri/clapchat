# Releasing the app

The release key never enters the repository. Gradle reads it from the environment:

| Variable | Meaning |
|---|---|
| `APK_KEYSTORE` | Path to the keystore (`.jks`) |
| `APK_KEYSTORE_PASSWORD` | Store and key password |
| `APK_KEY_ALIAS` | Key alias (default `clapchat`) |
| `APK_VERSION_CODE` / `APK_VERSION_NAME` | Version (defaults `3` / `0.2.0`) |

```sh
APK_KEYSTORE=... APK_KEYSTORE_PASSWORD=... APK_VERSION_CODE=3 APK_VERSION_NAME=0.2.0 \
  ./gradlew :composeApp:assembleRelease
apksigner verify --print-certs composeApp/build/outputs/apk/release/composeApp-release.apk
```

Without these variables the release build is unsigned. The maintainer's release tool reads `.apk-release`.
Tag releases `vX.Y.Z` on `main`; the version code only grows.
