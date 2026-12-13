# How to run Kscan

## What you need

- Android Studio (Ladybug or newer) or just a JDK 21 and the Android SDK.
- Android SDK platform 36, build-tools 36.
- A phone on Android 7.0 (API 24) or newer. Room scanning needs a phone with ARCore support.

## Build it locally

```
git clone https://github.com/karim-kamel-dev/Kscan.git
cd Kscan
./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk`. Install it on a phone with
`adb install -r app/build/outputs/apk/debug/app-debug.apk`, or copy the file to the phone and open
it (Android will ask you to allow installs from your file manager).

A release build expects a keystore that is not in this repository:

- `KEYSTORE_PATH` (or `my-upload-key.jks` in the project root)
- `STORE_PASSWORD`
- `KEY_PASSWORD`

Without those, build debug. `./gradlew assembleRelease` fails on the missing keystore, which is
intended: no signing key is stored here.

## Build it in the cloud

`.github/workflows/build-apk.yml` runs on every push to `main` and can also be started by hand
from the Actions tab. It creates a throwaway debug keystore, builds the debug APK, uploads it as
the `kscan-debug-apk` artifact, and attaches it to a pre-release tagged `debug-<run number>`.

## Run it

1. Open the app and pick a mode: room, object or face.
2. Room: allow the camera, then move slowly and keep the coverage and sharpness readings in the
   good range. The app tells you when a frame is too soft or too far.
3. Object: point at one object and orbit it. Depth is estimated, so keep the object filling the
   frame and avoid shiny or transparent surfaces.
4. Face: hold still while the landmarks lock.
5. When a capture finishes, open the viewer to look at the mesh and export it as GLB, OBJ, PLY or
   STL.

The debug console sheet in each mode shows the numbers a capture produced. Use it when a scan
comes out wrong: it is the only diagnostic the app has.

## Known limits

- ARCore is required for room capture and is not available on every phone.
- Monocular depth is an estimate. Expect the object to look right in shape and wrong in scale.
- Meshes are not watertight and are not cleaned up.
- Long captures on a low-memory phone can be killed by the system.
