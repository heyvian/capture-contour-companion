# Contour Scanner

Contour is an Android 3D scanner prototype. It turns camera depth and color into a metric mesh or point cloud on the phone. Live capture requires Android 8 or newer, OpenGL ES 3, and a rear camera with [ARCore Depth support](https://developers.google.com/ar/devices). Google Play Services for AR may need an initial install or update. The built-in sample can be viewed and exported on devices without ARCore Depth.

## Try a scan

1. Open **New scan** and choose **Object** for an on-device model, **Space** for nearby walls and work areas, or **PC photo scan** for automatic photos sent to a paired PC.
2. Start about an arm’s length away from a textured surface in good light. For an object, aim the reticle at its center before starting.
3. Move slowly around the subject and vary the camera height. Green points show surfaces that have been collected. Cover each important side.
4. Tap **Finish**, then drag or pinch to inspect the model. The app saves the model in **Your scans**.
5. Tap **Export model** to save a GLB or binary PLY file through Android’s document picker.

**Subject tracking** is optional and starts off for each scan. Turn it on, then tap a textured area on the stationary subject. The marker follows the selected 3D point as you move. Capture waits while the subject is outside the view, the selected depth is obscured, or the view appears blurry. Tap a different visible part of the same subject or turn tracking off at any time. Turning it off keeps the surfaces that were already captured. The camera uses continuous autofocus, and Contour checks local sharpness as a separate capture condition.

The scan pipeline uses ARCore camera poses, confidence-filtered raw depth, and lower-weight full depth to fill gaps. A sparse signed-distance field combines viewpoints and produces a colored surface. Sparse captures can export as point clouds. Object mode asks for the subject size and limits fusion to surfaces connected to the selected foreground within that volume. It clips a detected support plane beneath the object and uses 4.5 to 8 mm voxel spacing, depending on the selected size. Space mode uses a 2.6 cm grid. These are grid resolutions. The depth sensor and capture conditions set the limit on actual detail.

### Send a built-in camera scan to the PC

For fine detail, select **New scan → PC photo scan** or **Auto-capture photos** under PC processing. Keep the object still and centered as you move sideways around it. Contour saves overlapping JPEGs at the highest compatible ARCore camera image resolution it finds. After at least 12 photos, tap **Review and send**, select a PC and tap **Queue photo scan**. Captured scans start with **High detail** selected, and the queue respects your **Wait for Wi-Fi** setting.

Object scans also collect JPEGs while fusing depth. Tap **Send captured photos to PC** from the model review to use that photo set. To reuse or remove saved JPEGs, open **PC processing → Saved camera scans**. The PC photo mode needs ARCore camera tracking. Object and Space mesh capture also need ARCore Depth.

On-device capture, reconstruction and local storage take place on the phone. An export goes to the document provider you select. Transparent, reflective, thin and low-texture geometry can produce holes or distortions. This version uses vertex colors. Side-by-side tests on a physical phone are still needed to establish capture time, metric accuracy and coverage against Polycam.

For optional PC processing, generate an Android pairing invitation in Companion, then open **PC processing → Pair a PC → Scan QR code**. Contour has a built-in QR scanner. You can also paste the code. Choose the PC's Tailscale address before creating the invitation if you plan to connect over Tailscale from another network.

Open **Updates** on the home screen to check GitHub Releases. Contour verifies a signed release manifest and the APK checksum. Enable automatic Wi-Fi downloads to prepare updates while Contour is open. Android asks you to approve installation.

## Build

Use Android Studio or the Gradle wrapper with JDK 17 or newer and Android SDK 35.

```sh
./gradlew assembleDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Use `./gradlew lintDebug` to run Android lint.
