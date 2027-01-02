#!/bin/bash
# Run from an Apple silicon Mac with an iOS simulator booted and SharedLogic built.
set -euo pipefail
cd "$(dirname "$0")/../.."
out="$PWD/build/skyline-replay"
mkdir -p "$out"
simulator="${SIMULATOR_UDID:-booted}"
compile() {
    xcrun --sdk iphonesimulator swiftc -target arm64-apple-ios18.2-simulator \
        -sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
        -F sharedLogic/build/bin/iosSimulatorArm64/debugFramework \
        -framework SharedLogic -framework UIKit -Xlinker -dead_strip \
        iosApp/iosApp/{CameraSnapshot,ScanCamera,ScanRecorder,BlueprintPass,CameraPass,SceneLight,SpherePass,SpillLighting,OcclusionTrace,ForegroundFilter,WallFilter,RoofMask}.swift "$@"
}
optimize=-Onone
if [[ "${SIMCTL_CHILD_SKYLINE_PROFILE:-0}" == 1 ]]; then optimize=-O; fi
compile "$optimize" iosApp/iosApp/{OpticalPass,ShadowPass,FigurePass,FigureRig,ShinjiMesh}.swift iosApp/Tests/OpticalChecks.swift -o "$out/optical-checks"
if [[ "${1:-}" == --artwork || "${1:-}" == --street || "${1:-}" == --reflections ]]; then
    xcrun simctl spawn "$simulator" "$out/optical-checks" "$PWD/iosApp/iosApp" "$1"
    exit 0
fi
compile -O iosApp/iosApp/{OcclusionLab,SkylinePlacement,SkylinePlacementView,StylePicker,DisplayOrb,ScanControls,SlideArrow,SkylinePresetStore,TrackingHealth,LandmarkRegistration}.swift \
    iosApp/Tests/WorldLockChecks.swift -o "$out/world-lock"
xcrun simctl spawn "$simulator" "$out/world-lock" "$PWD/iosApp/iosApp/Sphere.metal" \
    "$out/first-frame.bgra" "$PWD/fixtures/skyline-replay.json"
xcrun simctl spawn "$simulator" "$out/optical-checks" "$PWD/iosApp/iosApp" "$out/optical"

if python3 -c 'import numpy, PIL' 2>/dev/null; then
    python3 -B iosApp/Tests/occlusion_review.py "$out/optical.occlusion" --check-replay
fi

# Reuse the production pipeline for fixed camera, scale and animation samples.
compare_mesh() {
    xcrun simctl spawn "$simulator" "$out/optical-checks" "$PWD/iosApp/iosApp" "$out/$1" "$2"
}
compare_mesh original -
asset="$PWD/iosApp/iosApp/Models/MputtoSphere.bin"
compare_mesh mputto "$asset"

# Optional full-resolution crops for visual inspection, in reading order.
if command -v ffmpeg >/dev/null; then
    cat "$out"/first-frame.{open,turn,blink}.bgra "$out"/optical.roof.bgra \
        "$out"/optical.show-{11.0,19.0,26.75,28.0,31.0,35.0,39.0,43.0,54.0,59.0,60.0,60.7}.bgra |
        ffmpeg -y -loglevel error -f rawvideo -pixel_format bgra -video_size 1920x1080 -i - \
            -vf 'crop=480:380:720:310,tile=4x4' -frames:v 1 "$out/review.png"
fi
