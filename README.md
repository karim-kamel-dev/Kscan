# Kscan (MeshCraft 3D)

An offline Android app that scans a room, an object or a face with the phone camera and turns it
into a 3D mesh you can export. Kotlin and Jetpack Compose, no account, no upload.

**Status: experimental, incomplete.** It is a working prototype, not a finished scanner. Some
parts build a usable mesh, some are rough, and nothing here has been measured against a real
scanner. Expect crashes and wrong numbers.

## What it can do

- Three capture modes: room, object and face.
- Room: ARCore camera and pose, a floor-plane detector, depth fusion and marching cubes to build
  a mesh, with keyframe filtering and a quality guard while you move.
- Object: monocular depth from a LiteRT MiDaS model, so it does not need ARCore hardware.
- Face: MediaPipe face landmarks, used to place and orient the face mesh.
- Export to GLB, OBJ, PLY and STL from the same canonical mesh.
- A viewer panel for the result, and a debug console sheet with the numbers behind a capture.
- Sessions are stored locally on the device.

## What it cannot do

- No accuracy guarantee: depth is estimated, geometry is not watertight, and scale for object
  scans is not measured.
- Room capture needs ARCore support; without it that mode cannot run.
- No mesh editing or cleanup after a scan, no merging of two scans, no texture baking.
- No cloud, no accounts, no sync. Sessions live on the phone.
- No automated tests that cover the reconstruction; the only test file is the generated example.
- Interface is English only, and the application package is still the placeholder
  `com.aistudio.meshcraft3d.kzxmpq`.

## How to run

Build and install steps, and what the CI workflow does: [HOW-TO-RUN.md](HOW-TO-RUN.md).

Short version: open the project in Android Studio (Android SDK 36, JDK 21), or run
`./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk` on an Android
phone (Android 7.0 or newer).

## Licence

MIT, see [LICENSE](LICENSE). The bundled model files (`face_landmarker.task`,
`midas_small_256_fp16.tflite`) come from Google's MediaPipe and MiDaS releases and keep their own
licences.
