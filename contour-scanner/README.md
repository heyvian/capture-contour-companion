# Contour Scanner

Contour is an Android 3D scanner prototype. It turns camera depth and color into a metric mesh or point cloud on the phone. Live capture requires Android 8 or newer, OpenGL ES 3, and a rear camera with [ARCore Depth support](https://developers.google.com/ar/devices). Google Play Services for AR may need an initial install or update.

## Try a scan

1. Open **New scan** and choose **PC photo scan** for detailed reconstruction on a paired PC, **Object** for an on-device depth preview, or **Space** for nearby walls and work areas.
2. Start about an arm’s length away from a textured surface in good light. In Object mode, choose the closest size range and tap well inside the subject's outline before scanning.
3. Move slowly around the subject and vary the camera height. Green points show surfaces that have been collected. Cover each important side.
4. Tap **Finish**, then drag or pinch to inspect the model. The app saves the model in **Your scans**.
5. Tap **Export model** to save a GLB or binary PLY file through Android’s document picker.

Use **Track subject** in Object and Space scans to follow a tapped area. Contour pauses depth and photo capture when that area looks blurry, leaves view, or the camera reports that autofocus is adjusting. Tap another visible detail during a scan to move the tracking target. In Object mode the first tap sets the scan bounds, which stay in place during retargeting. Space scans start with tracking off for room sweeps. Tap any surface to enable tracking.

ARCore controls continuous lens autofocus during Object and Space scans and in the AR photo camera. The PC photo scan camera can directly move the lens autofocus region and lock focus at the tapped distance.

The scan pipeline combines ARCore camera poses and confidence-filtered raw depth in a sparse signed-distance field. Sparse captures can export as point clouds. Object mode uses full depth for subject selection and support surface detection and fuses repeated raw depth measurements for its preview. The capture bounds sit at the selected height. When Contour detects the table or floor below the subject, it removes depth on and below that surface. Object mode uses 4 to 8 mm voxel spacing depending on the selected size. Space mode also incorporates lower-weight full depth and uses a 2.6 cm grid. These are grid resolutions. The depth sensor and capture conditions set the limit on actual detail.

### Send a built-in camera scan to the PC

For fine detail, select **New scan → PC photo scan** or **Auto-capture photos** under PC processing. Keep the object still and centered as you move sideways around it. Contour saves overlapping JPEGs from the rear camera. After at least 12 photos, tap **Review and send**, select a PC and tap **Queue photo scan**. Captured scans start with **High detail** selected, and the queue respects your **Wait for Wi-Fi** setting.

Tap a textured part of the subject to set the camera's autofocus. With **Track subject** enabled, Contour follows that area in the preview, moves the autofocus region when needed, and pauses capture if it loses the selected area or sees blur. Turn tracking off to lock focus at a tapped distance. **Camera options → Use AR camera** switches to the original ARCore capture path.

Enter an optional **Scan title** before queuing photos. Open a saved scan and use **Scan options → Rename scan** to change its title in your phone library.

**Maximum detail** uses COLMAP's Extreme preset on one updated PC. It can use photos at higher resolution and takes more time and GPU memory. To reuse an earlier photo set, open the PC model from **Your scans** and choose **Scan options → Reprocess at higher quality**. The PC uses the saved original photos and returns a separate result to the same library.

Object scans also collect JPEGs while fusing depth. Tap **Send captured photos to PC** from the model review to use that photo set. To reuse or remove saved JPEGs, open **PC processing → Saved camera scans**. The AR camera needs ARCore camera tracking. Object and Space mesh capture need ARCore Depth.

Open **PC processing** to resume existing queued uploads when a permitted route is available. Use **Retry now** on a waiting transfer to make another connection attempt. Wi-Fi-only transfers check the route used by the active VPN when one is connected.

Completed jobs from a paired PC appear under **Your scans** on the home screen. Tap a PC scan to download it into the 3D viewer. The downloaded copy stays in the library for offline viewing and export. Very large models open as point-cloud previews. **PC processing → PC jobs** still offers the original PLY. PC reconstruction coordinates have an arbitrary scale unless a scale reference was provided.

On-device capture, reconstruction and local storage take place on the phone. An export goes to the document provider you select. Transparent, reflective, thin and low-texture geometry can produce holes or distortions. This version uses vertex colors. Side-by-side tests on a physical phone are still needed to establish capture time, metric accuracy and coverage against Polycam.

For optional PC processing, generate an Android pairing invitation in Companion, then open **PC processing → Pair a PC → Scan QR code**. Contour has a built-in QR scanner. You can also paste the code. Choose the PC's Tailscale address before creating the invitation if you plan to connect over Tailscale from another network.

Open **Updates** on the home screen to check GitHub Releases. Contour verifies a signed release manifest and the APK checksum. Enable automatic Wi-Fi downloads to prepare updates while Contour is open. Android asks you to approve installation.

## Build

Use Android Studio or the Gradle wrapper with JDK 17 or newer and Android SDK 35.

```sh
./gradlew assembleDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Use `./gradlew lintDebug` to run Android lint.
