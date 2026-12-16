# iOS app (scaffold)

The shared UI and project model already compile for iOS (`iosArm64`, `iosSimulatorArm64`, `iosX64`), and
`composeApp` produces the `ClapchatApp` framework. What is left before an iOS release:

- an Xcode project that embeds the framework and shows `MainViewController()`;
- `IosPlatform` (`composeApp/src/iosMain`): photo picker (PHPicker), QR scanning (AVCapture), background
  uploads (`URLSession` background configuration, resumable with the same `Upload-Offset` protocol), saving
  exports to Photos;
- `AvPreviewPlayer`: the preview as an `AVMutableComposition` with one time range per clip and `scaleTimeRange`
  for speed — the counterpart of the Android Media3 playlist.

Building needs macOS with Xcode: `./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64`.
