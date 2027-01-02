# Night skyline scanning

> The roof scan described here has been replaced by the [Blueprint scan](COORDINATES.md#blueprint-scan), and its code is gone. The measurements remain as a record.

## What the camera can establish

The app needs three well-separated directions where a sphere can sit against a plausible roof. A strong horizontal edge alone could be a reflection, sign, headlight or window. Both native camera paths provide a tracked view and 8-bit luminance, with the CPU crop mapped to the display. They can support a directional estimate even when a building is hundreds of meters away. A single view cannot determine the building's scale. The app keeps its editable 500 m range assumption, manual roof masking and manual alignment.

The old scanner used fixed gradient thresholds, absolute texture limits and one preceding frame with no age limit. Low-contrast roofs could fail the gradient test while a broad glow over a textured street could pass. A noisy pair of frames could also outweigh all earlier observations. Measuring a step at the center of the pixel above or below the roof introduced a half-cell offset even on a perfectly sharp step.

## Evidence and tradeoffs

* [Hasinoff and colleagues on low-light burst photography](https://research.google/pubs/burst-photography-for-high-dynamic-range-and-low-light-imaging-on-mobile-cameras/) show why moving frames need alignment before combining evidence. Their system uses raw images, controlled exposures and image registration. Here the AR session owns exposure and pose. The lightweight alternative is to combine only roof observations after projecting them into a common camera. This leaves the displayed video unchanged.
* [NIST on robust scale estimation](https://www.itl.nist.gov/div898/handbook/eda/section3/eda356.htm) explains the median's resistance to extreme values. The scanner estimates background variation from the median absolute difference between neighboring rows in the top fifth. A few lights can produce large gradients there without dominating the threshold. This is a relative noise indicator. It does not measure lux or sensor gain.
* [Wen-Nung Lie and colleagues on skyline extraction](https://www.sciencedirect.com/science/article/abs/pii/S0167865504002302) describe luminance edges and a connected path across the view. Gaps are useful in this app because a site needs independent support. The scanner allows empty columns and interpolates the guide wave only. A neural sky mask could help separate objects in more complex scenes, but would need labeled nighttime examples, evaluation through glass and an inference budget on each target.

## Implementation on both platforms

1. Sample nine subcell centers in each of 160 × 160 cells of the displayed view. Respect camera rotation, plane stride and cropping. The mean reduces the effect of noisy individual pixels. Under an ideal independent equal-variance model, nine samples have two thirds the standard deviation of the old four-sample mean. Real samples can be correlated or duplicated.
2. `SkylineDetector` compares two-row averages on both sides of each possible step. The minimum difference is three luma codes or 1.5 times the estimated variation, whichever is larger. An 11-column neighborhood must show a coherent change. Strong mixed signs can come from windows next to dark walls. Each column has a capped vote. At least four columns must change sharply at the boundary, which suppresses broad glows.
3. Require more texture below than above and prefer the first supported boundary over luminous streets farther down. The estimated row is the boundary between the two sample centers. Only measured edges can seed placement.
4. `SkylineScan` samples at intervals of at least 320 ms. Up to six observations fit in 1.75 s. The latest one must be under 550 ms old. Reproject each earlier edge at the assumed range and keep the nearest match within 2.5 grid cells per sample. Require the latest frame and at least half the earlier observations, with three total confirmations for a normal scan and two for Reduce Motion. Average confirmed heights in that view and penalize missing votes before selecting the separated trio. Tracking loss and rescan discard the history.
5. The app suggests better lighting for dark, unsupported views, holding steady for stale or inconsistent observations, and reframing for insufficient supported roofs. These hints describe observed conditions. A dark scene with enough contrast can still succeed.

The numerical cutoffs are empirical and refer to the displayed 160-cell grid. No camera images leave the device or enter presets.

## What changed in replay

The comparison used a JVM harness with the pre-change scanner from the working tree at `2ed5223` and the revised detector and voting logic. It supplied identical synthetic 160 × 160 inputs directly to the shared API, holding native camera sampling constant. Repeating the sweep after limiting the match search to nearby columns gave the same results. These are engineering fixtures used during development. Their scores cannot predict the success rate on a particular phone or street.

Each condition comprised 32 scans of three buildings with known roof rows. The image had sky values of 19–22, windows eight codes brighter than the façade, a varying global offset, and independent uniform noise of ±3 codes per cell. Each scan used six samples. A completed scan offered three sites. An accurate scan also put each foot within its building and less than 1.5 grid rows from the actual step. One grid row spans 6.75 pixels in a 1080-pixel-high view.

| Façade minus sky in luma codes | Earlier completed | Revised completed | Revised accurate | Largest revised vertical error, rows |
|---|---:|---:|---:|---:|
| +20 | 32/32 | 32/32 | 32/32 | <0.01 |
| +4 | 0/32 | 32/32 | 32/32 | 1.34 |
| −4 | 0/32 | 32/32 | 32/32 | 1.34 |
| −6 | 0/32 | 32/32 | 32/32 | 0.34 |
| +3 | 0/32 | 32/32 | 24/32 | 1.84 |

The old detector also offered sites over three smooth Gaussian light pools. The revised detector rejected that fixture, isolated lights, a single bright line, a late two-frame scene substitution and stale history. In 320 extra synthetic noise-only scans it offered zero triples. A separate local check on one previously available nighttime image returned three sites with the nine-tap sampling pattern. Repeating one image cannot verify motion, ground truth, drift or the AR camera's exposure behavior.

### Reproduction

Run the shared tests from the project root.

```sh
./gradlew :sharedLogic:testAndroidHostTest :sharedLogic:iosSimulatorArm64Test \
  -Pkotlin.compiler.execution.strategy=in-process
```

`NightScanTest` runs a subset of the sweep and tests motion, transient bad exposure, stale evidence and false positives. To repeat the expanded comparison, use its `run` and `city` helpers with each signed contrast above, seeds 0 through 31 and image seed `6 * seed + frame`. Count `CHOOSING` results and apply `rowError` to those results. For the noise-only check, initialize Kotlin `Random(seed)` for the same 32 seeds at each of five amplitudes (4, 6, 9, 12 and 20). Draw uniform integer luma centered at 32 with inclusive bounds. Test one repeated sample, then six fresh samples per seed.

## Remaining field checks

Use the [handheld protocol](IPHONE_FIELD_CHECK.md) on iPhone and repeat the same route on an ARCore phone. Test dusk and full darkness, open views and glass, interior lights on and off, portrait and landscape, a stationary hold and a slow pan. For each condition track successful scans, false triples, rejections, time to choose and the vertical distance from each displayed base to a manually identified roof. Measure the same corner after panning away and back. Keep tracking failures separate from detector errors and inspect frame-time spikes during camera sampling.

Broad reflections with genuine texture can still resemble buildings. Tilting far enough to lose clear sky compromises the noise estimate. Featureless dark silhouettes can lack enough support below their edge, and the faintest fixtures already show a loss of precision. Reframe, reduce reflections, or choose manual placement when the evidence is weak. No luma-only detector can recover detail that the camera clipped to black.
