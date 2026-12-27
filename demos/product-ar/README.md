# Forma on two phones

Phone 1 shows a product photo with two tracking tags. Phone 2 reads the tags
through its camera and draws the matching model above the photo. The phones
do not pair or exchange messages. Camera frames stay on the viewer.

[Concept 1 · Selecting Halo](concepts/01-select-halo.png) ·
[Concept 2 · Viewing Halo in AR](concepts/02-halo-ar.png)

## Open the demo

1. Serve this folder as a static site over HTTPS. Both phones must trust the
   certificate, and its name or IP must match the URL. For a local demo, put
   both phones and the computer on the same Wi-Fi network. Use a certificate
   for the computer's LAN address issued by a CA both phones trust. Keep the
   key outside the served folder. To use the example below, install Node.js
   and npm, substitute your LAN IP and certificate paths, and run the command
   from the repository root.

   ```sh
   npx http-server@14.1.1 demos/product-ar -a 192.168.1.20 -p 8443 -S \
     -C /path/to/cert.pem -K /path/to/key.pem -c-1
   ```

2. Open `https://192.168.1.20:8443/` on both phones using your address. Resolve
   any certificate warning before continuing. Plain HTTP on a LAN IP will
   block camera access. No build or native app is required.
3. On phone 1 choose **Open catalog** (`/#catalog`), select a piece, turn up
   screen brightness and lay the phone flat. Avoid glare.
4. On phone 2 choose **Start AR camera** (`/#viewer`) and allow camera access.
   Frame both black squares, with the photo filling most of the shorter
   screen dimension. Tilt the camera slightly to see the model's height.

Use browsers with JavaScript, import maps and WebGL 2. The viewer also needs
Web Workers and camera access via `getUserMedia`. It requests the rear camera
and no audio. Both phones need access to jsDelivr for Three.js 0.180.0.
The viewer loads js-aruco at commit `2203d4b` in a worker.

## Tracking assumptions

The tags identify the piece and define the square photo's pose. The viewer
uses the same centered cover crop as the video and assumes a 60° field of
view along the uncropped frame's longer axis. Lens choice, zoom and digital
stabilization can shift the overlay. Scale is relative to the photo.

The photo is one unit wide. +X points right, +Z toward the photo's bottom
edge and +Y out of the screen. The model's longest dimension is 0.64 units.
Its base floats 0.085 units above the photo, with the shadow on the photo.

## Manual checks

- **Selection.** Switch between Halo (red lamp), Cove (blue chair) and Reed
  (green vase). The viewer label and model should follow each selection.
  Returning to **Collection** should clear the overlay.
- **Loss and recovery.** Start with one tag covered. Both tags should be
  required to lock. After lock, briefly covering one can preserve the pose.
  Hide both for a second and the model should disappear. Reveal both and
  it should return without a reload.
- **Rotation.** Rotate the catalog phone, then turn the viewer between
  portrait and landscape. Reframe both tags. The model should stay centered
  over the photo and follow its orientation without flipping.
- **Permissions and cleanup.** Deny camera access, grant it in site settings
  and tap **Try again**. Background the viewer, return and tap **Resume
  camera**. Tracking should restart. **Close** should release the camera
  and return to the role chooser.
