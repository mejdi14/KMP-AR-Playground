# Recording a building scan

Every scan on the iPhone can leave a recording that replays through the real scan code on a Mac. The video shows what the camera saw. The exact images and poses given to the survey show why a wall was accepted, refused or never found.

Recordings contain full camera images. They stay in the app's own storage until they are copied over a cable or the same network, or deleted. Nothing is uploaded and no sound is recorded. Keep copies outside Git.

## Where it is

One directory per scan in the app's container: `Documents/Scans/scan-yyyyMMdd-HHmmss-SSS/`, in UTC. The newest five are kept. A directory without an `end` event was cut short and is still readable.

| File | Contents |
| --- | --- |
| `events.jsonl` | One JSON object a line, in the order things happened |
| `views.bin` | The images read by the survey, uncompressed, one after another |
| `camera.mov` | HEVC, 1280 pixels wide (960 high for the usual 4:3 camera, 720 in the 4K mode), at most 30 frames a second, in sensor orientation, no sound |

## Conventions

- `time` is `CACurrentMediaTime()`, `cameraTime` is the camera image's timestamp, and `seconds` is the display clock passed to `BlueprintScan.advance`. All are seconds.
- A video frame's presentation time is its `cameraTime` minus `videoStart`.
- `camera` is always these 15 numbers, exactly as passed to `PlacementCamera.create`: origin x, y, z, rotation qx, qy, qz, qw, width, height, p00, p11, p02, p12, near, far.
- Matrices are column-major. Pixels start at the top left. Numbers keep full double precision. A value that is not finite is left out.
- `displayToImage` maps shares of the display, 0 to 1 from the top left, to shares of the sensor image.
- `phase`, `slot` and `model` are Kotlin enum names. `tracking` and its reasons are `TrackingHealth.Reason` values. `orientation` and `thermal` are the iOS numbers.
- Readers ignore unknown events and fields.

## Events

Every event has `event` and `time`.

| Event | Fields | When |
| --- | --- | --- |
| `start` | `version` (1), `os`, `device`, `build`, `model`, `trackingBefore` | `rescan()` made a new `BlueprintScan`. `trackingBefore` lists `{time, reason}` changes since the previous scan began, including the one that ended it, so a slow start is visible |
| `video` | `videoStart`, `width`, `height` | First video frame |
| `frame` | `cameraTime`, `fresh`, `seconds`, `camera`, `displayToImage` (9), `orientation`, `reducedMotion`, `tracking`, `exposure`, `ev`, `thermal`, `phase`, `status`, `readout`, `offersSpot`, `walls` (panels drawn, not walls measured), `video` | Every call to `BlueprintScan.advance`, including redraws of the same image. `phase` to `walls` describe its result. `video` is `written`, `dropped` or `skipped` |
| `view` | `id`, `cameraTime`, `camera`, `width`, `height`, `tintWidth`, `tintHeight`, `offset`, `lumaBytes`, `tintBytes`, `milliseconds`, `added`, `samples`, `dark` | One image the surveyor read. `camera` is the half-size sensor camera. At `offset` in `views.bin` come `lumaBytes` of 8-bit luminance, then `tintBytes` of Cb and Cr in turn. `tintBytes` is 0 without color. `samples` and `dark` exist when `added` is true |
| `accept` | `view` | The main thread handed that view's survey to `BlueprintScan.accept` |
| `model` | `slot` (`SceneModel` name) | Set at the start and after each change |
| `floor` | `value` | `correctFloor` |
| `tap` | `x`, `y`, `seconds`, `cameraTime`, `placed` | `BlueprintScan.tap`, in display pixels. `cameraTime` names the frame that was on screen, which the tap is judged against |
| `offer` | `seconds`, `placed` | `BlueprintScan.takeOffer` |
| `tracking` | `reason` | Tracking health changed |
| `end` | `reason`, `frames`, `views`, `videoFrames`, `videoDropped`, `viewsOmitted`, `error` | `placed`, `finished`, `skipped`, `rescan`, `trackingLost`, `reset`, `suspended`, `timeLimit`, `switchedOff`, or `failed` with an `error`. A spot chosen in the scan ends with `finished`, a tap on a floor measured nearby with `placed` |

`events.jsonl` is ordered by the main thread, except `view`, which comes from the survey queue and always precedes its own `accept`. Replaying the `view` events in order through one `SiteSurveyor`, and the main-thread events in order through one `BlueprintScan`, gives the same result as on the phone.

View ids start at 0 and count omitted views too. Images are omitted past 60 or when six are waiting for the disk. An `accept` can then name a view without a `view` event, and the replay is no longer exact from there.
