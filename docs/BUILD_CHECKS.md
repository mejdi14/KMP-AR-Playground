# Build checks

Run the commands from the repository root. This records the Night Sphere starter baseline at `05ad6fe`.

## Toolchain and targets

- Gradle Wrapper 9.9.3 uses the Azul Java 21 daemon toolchain declared in `gradle/gradle-daemon-jvm.properties`. On the baseline host, OpenJDK 26.0.1 launched the wrapper. The project pins Kotlin 2.5.0 and Android Gradle Plugin 9.3.1.
- Android builds use SDK 37.1, target API 37 and support API 24 and later. Set `sdk.dir` in the ignored `local.properties` if Gradle cannot find the SDK. Gradle can install missing SDK packages when licenses are accepted and the SDK directory is writable.
- The iOS app targets iOS 18.2 and later. The baseline host is Apple silicon with Xcode 26.6 (17F113) and iOS 26.5 device and simulator SDKs. Xcode exposes the `iosApp` scheme. The target's Gradle build phase runs `:sharedLogic:embedAndSignAppleFrameworkForXcode` to build and link the static `SharedLogic` framework for `iosArm64` or `iosSimulatorArm64`.
- For device signing, add `TEAM_ID = YOUR_TEAM_ID` to the optional, ignored `iosApp/Configuration/Local.xcconfig`. The unsigned simulator command needs no signing team. Keep provisioning profiles, signing keys and Android keystores local.

## Commands

```sh
./gradlew --version
xcodebuild -version
xcodebuild -showsdks
xcodebuild -project iosApp/iosApp.xcodeproj -list

./gradlew :androidApp:assembleDebug \
  :sharedLogic:testAndroidHostTest :sharedUI:testAndroidHostTest \
  :sharedLogic:iosSimulatorArm64Test --continue --console=plain

xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath "$PWD/build/ios-baseline" \
  CODE_SIGNING_ALLOWED=NO DEVELOPMENT_TEAM= build

xcrun swiftc iosApp/iosApp/CameraAccessState.swift \
  iosApp/Tests/CameraAccessStateChecks.swift \
  -module-cache-path build/ios-baseline/CameraCheckModuleCache \
  -o build/ios-baseline/camera-access-checks
build/ios-baseline/camera-access-checks
```

On the baseline host, Gradle's default IPv4 route received a missing-resource response for the AGP 9.3.1 marker while IPv6 reached the published artifact. If that recurs on an IPv6-capable network, run `export JAVA_TOOL_OPTIONS='-Djava.net.preferIPv6Addresses=true'` in the build shell and retry with `--refresh-dependencies --no-daemon` once. The same environment variable reaches Gradle when running the Xcode command.

## Baseline results

- Android debug assembly produced `androidApp/build/outputs/apk/debug/androidApp-debug.apk`. The two Android host test tasks passed three tests total. The KMP iOS simulator task passed two tests. Gradle installed the previously missing SDK 37.1 platform during the successful run.
- The unsigned Xcode build produced `build/ios-baseline/Build/Products/Debug-iphonesimulator/KMPARPlayground.app` and linked the static arm64 simulator framework. The iOS startup change uses the bundle identifier `com.kmparplayground.nightsphere`.
- The restricted execution environment initially blocked the Gradle wrapper lock and simulator service access. Running with normal host access and the IPv6 setting above cleared those baseline build blockers without changing pinned dependencies.

## Device inventory

Use `xcrun simctl list devices available`, `xcrun devicectl list devices`, and `adb devices -l` locally. Keep device identifiers and personal names out of reports and source control. The baseline host had iOS 26.5 simulators for iPhone 17 Pro, iPhone 17e and iPad Pro 11-inch (M5), and one configured Android virtual device. The paired Apple device was disconnected and ADB listed no connected targets. Camera tracking and apartment validation remain pending on physical hardware.
