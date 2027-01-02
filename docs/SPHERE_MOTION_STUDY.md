# Sphere motion on iOS and Android

The largest jump in the opening gaze fell from **22.48 to 15.89 pixels per frame at 60 Hz** in a fixed-camera projection test. The change comes from the shared animation. The test isolates the speed of the display artwork from tracking error and GPU presentation time.

## What changed

The old 260 ms dart and 70 ms eyelid closure left few intermediate positions at 24–30 Hz. A fixed world anchor alone cannot smooth this motion. [CharacterAnimation.kt](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/CharacterAnimation.kt) now gives the first dart 370 ms and halves its overshoot to 0.02 radians. The roll trails the gaze by 45 ms. A blink takes 110 ms to close, holds for 45 ms and reopens over 190 ms. The two eyes retain their 30–40 ms stagger.

The timing draws on [research on coordinated gaze and head movement](https://journals.plos.org/plosone/article?id=10.1371/journal.pone.0121035) and [a review of blink kinematics](https://www.frontiersin.org/journals/systems-neuroscience/articles/10.3389/fnsys.2023.1242654/full). The exact delays are artistic choices for a large curved display. The slight tilt adds follow-through while the housing, base, camera and placement stay independent of the animation.

### Choosing the curve

The old cubic position curve stopped at each pose with an abrupt change in acceleration. [Lynch and Park compare cubic, quintic and S-curve timing](https://modernrobotics.northwestern.edu/nu-gm-book-resource/9-1-and-9-2-point-to-point-trajectories-part-2-of-2/). A standard rest-to-rest quintic would smooth acceleration but raise peak speed from 1.5 to 1.875 times the average at equal duration. That would increase the largest movement between frames.

The new curve integrates a smooth velocity ramp over the first third of each move, cruises for one third and brakes symmetrically. Velocity and acceleration reach zero at each hold. Peak speed remains 1.5 times the average. Peak acceleration for the same distance and duration rises from 6 to 6.75 times distance divided by duration squared, so the faster turns also get more time. The same easing shapes eye expressions, fades and palette changes.

### Light Show

The spin now makes four turns, accelerating over 1.8 s from 26 s and braking over 0.64 s once the forms fully cover it at 30.18 s. The previous clamp stopped a fast rotation in a single sample. The old 40 s jump back to an opening pose was also hidden by the forms. An explicit return to center and a final smile now keep the phase continuous until the 60 s blackout.

Both renderers get signed yaw velocity in radians per second directly from the trajectory for motion blur. Dropped samples cannot inflate the exposure estimate. Pause and Reduce Motion return zero for this cue. Reduce Motion also removes spin, roll and streaks, limits gaze and holds the forms in place. The continuous character still loops at 12 s without a second wake.

## Measurements

The same JVM sampler evaluated the original timeline at `2ed5223` and the revised timeline over the full 12 s Blue Character loop. Each cell gives the worst case over seeds 0 through 31 and all frames at the stated rate. The horizontal marker follows yaw alone on a centered sphere of radius 80 m at 500 m range. With a 1200 px focal length its offset is `1200 × 80 × sin(yaw) / (500 − 80 × cos(yaw))`. The eyelid step is the largest absolute change in either normalized openness value, where 1 is fully open.

| Sampling rate | Marker before → after, px/frame | Eyelid before → after, fraction/frame | Peak yaw acceleration before → after, rad/s² |
|---|---:|---:|---:|
| 24 Hz | 54.07 → 39.66 | 0.775 → 0.565 | 65.83 → 45.97 |
| 30 Hz | 44.85 → 31.72 | 0.659 → 0.452 | 72.10 → 48.13 |
| 60 Hz | 22.48 → 15.89 | 0.350 → 0.227 | 78.28 → 50.14 |
| 120 Hz | 11.29 → 7.95 | 0.178 → 0.114 | 86.13 → 50.60 |

Acceleration uses second differences of the yaw samples. At 60 Hz, the peak third difference scaled to radians per second cubed fell from 3,413 to 1,541. Compare these sampled values at the same rate. The projection omits pitch, roll, eyelid shape, occlusion and shader blur. It measures the motion of a reference point on the display. Pixel displacement scales with the apparent sphere size.

## Verification

All nine shared animation tests passed in an isolated Kotlin/JVM run. [CharacterAnimationTest](../sharedLogic/src/commonTest/kotlin/com/mejdi14/kmp_ar_playground/CharacterAnimationTest.kt) bounds frame steps, acceleration and jerk across the four rates. [ShowTest](../sharedLogic/src/commonTest/kotlin/com/mejdi14/kmp_ar_playground/ShowTest.kt) compares the velocity cue to a 240 Hz central difference through the minute up to blackout, with a 0.012 rad/s tolerance. Other checks cover dropped frames, loops, pauses, restarts and Reduce Motion. Run both test classes on the Android host and a booted arm64 iOS simulator from the repository root.

```sh
./gradlew :sharedLogic:testAndroidHostTest :sharedLogic:iosSimulatorArm64Test \
  -Pkotlin.compiler.execution.strategy=in-process
```

On each physical phone, check the 1.26 s dart, 1.56 s blink, 7–8.5 s return, 26–31 s spin and 54–60 s smile and fade. Watch at normal speed with the phone stationary, then while panning past a lit roof edge. The gaze should settle before the tilt, a paused visor should look sharp, and the base should stay fixed to its landmark. Compare frame intervals in daylight and low light. Saturated highlights, repeated camera frames, prolonged GPU work and tracking loss can all change the impression of smoothness. The synthetic timing measurements alone cannot establish handheld realism or sustained device frame rate.
