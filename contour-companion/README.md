# Contour Companion

Contour Companion receives Contour’s photo sets and runs COLMAP on a Windows PC. The Windows installer is a 64-bit per-user test build. Companion opens its dashboard in the browser and keeps processing when you close the tab. Use **Stop Companion** before replacing or uninstalling it. Uninstall preserves jobs and pairings under `%LOCALAPPDATA%\Contour Companion`.

## Set up the PCs

1. Run the same setup EXE on each Windows PC. Open **Contour Companion** from Start. Allow it on private networks if Windows Firewall prompts.
2. In the dashboard, click **Install COLMAP**. Companion verifies the published SHA-256, extracts the CUDA-enabled engine, and sets its path automatically. **Advanced settings** can point to an existing installation. The dense pipeline needs a compatible NVIDIA GPU and driver.
3. Choose each PC’s reachable address in the dashboard. Use **Use Tailscale address** for a detected MagicDNS name. With Tailscale connected on both devices, that name also works away from home and stays the same when the local IP changes. Companion uses TCP port 47653 for paired connections.
4. On each PC, choose **Pair Android**. In Contour on Android, open **PC processing → Pair a PC → Scan QR code**. You can also copy and paste the code. A code expires after ten minutes and can be used once.

Click the QR image to enlarge it. The compact QR works with Android 0.2.3 and later. Existing Android installations can still use the copied text code. Install an app update over an existing build to keep pairings.

Use **Check for updates** to compare the installed COLMAP version and, for a matched Windows GeForce GPU, check NVIDIA’s Game Ready driver listing. A COLMAP update installs into a versioned directory. Companion verifies the NVIDIA installer’s Windows signature and opens it with Windows approval. For other GPU setups, the dashboard links to NVIDIA App.

Driver download and installation progress appear under **Software updates**. While the NVIDIA installer is active, Companion pauses processing and Android shows the driver update status. Existing scans remain queued.

## Submit a scan

Take 12–250 overlapping JPEGs of a still subject. In **PC processing**, tap **Choose JPEGs**, select a quality, then choose **Suggested PC** or a specific machine. Contour factors in queue depth, GPU, VRAM, CPU threads and past scan times when available. **Wait for Wi-Fi** stages the photos on the phone and lets Android schedule transfer on a Wi-Fi connection. The choice applies to each new upload. With the switch enabled, model downloads also use Wi-Fi.

Choose **Maximum detail** for COLMAP's Extreme preset on a single PC. Use **Reprocess at maximum detail** in the scan queue to create an additional result from a completed job's original photos. Keep the job and its input archive on the PC to reprocess it.

Companion stores received photos locally. When a job is ready, save its PLY from the phone or Windows dashboard. Photogrammetry results have relative scale unless calibrated separately. Surfaces may include holes and a sparse result can be a point cloud. Contour’s original on-device depth mode remains available.

## Split a large scan

On the secondary PC, choose **Pair another PC**. Paste that code into **Split processing** on the main PC. Pair both PCs individually with Android so it can check availability and show the split option. The split suggestion appears for 80 or more photos when both linked PCs are idle, the engine is set up and each PC reports at least 4 GiB of VRAM.

The main PC aligns the photos and shares the undistorted images with the partner. Both machines calculate separate batches of photometric depth maps. The main PC merges those maps and runs fusion and meshing. Transfer time and scene complexity affect the speed-up. If a split fails or the partner is busy, the main PC can retry the reconstruction by itself. Standard single-PC capture uses COLMAP’s normal dense pipeline.

## Pairing and files

The code includes the PC’s TLS certificate fingerprint and a random one-time invitation. Each phone or partner PC has a revocable credential. Android photo access and PC-to-PC depth submission use separate permissions. The dashboard only listens on localhost. Photos and intermediate processing files stay on the linked devices. Completed jobs and their received photos can be deleted from the Windows dashboard.

## Build from source

Use Go 1.25 or newer and NSIS 3.x. From this directory, build the Windows executable at `dist/ContourCompanion.exe` with `GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -buildvcs=false -trimpath -ldflags="-s -w -H windowsgui" -o dist/ContourCompanion.exe .`. Run `makensis -NOCD installer/Contour.nsi` from the same directory. The Android source is in the separate Contour Scanner project.

**Check app updates** checks Companion itself against the signed manifest in the project's GitHub Releases. If enabled, automatic updates run while Companion is open and restart it after active scans finish.
