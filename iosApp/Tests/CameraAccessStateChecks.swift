import AVFoundation

@main
struct CameraAccessStateChecks {
    static func main() {
        let cases: [(AVAuthorizationStatus, CameraAccessState, CameraAccessState)] = [
            (.notDetermined, .needsPermission, .retryPermission),
            (.authorized, .authorized, .authorized),
            (.denied, .denied, .denied),
            (.restricted, .restricted, .restricted),
        ]

        for (authorization, initial, afterRequest) in cases {
            let before = CameraAccessState(supportsWorldTracking: true, authorization: authorization)
            precondition(before == initial, "Unexpected camera access before a request for \(authorization)")

            let after = CameraAccessState(
                supportsWorldTracking: true,
                authorization: authorization,
                requestCompleted: true
            )
            precondition(after == afterRequest, "Unexpected camera access after a request for \(authorization)")

            let unsupported = CameraAccessState(supportsWorldTracking: false, authorization: authorization)
            precondition(unsupported == .unsupported, "Camera access bypassed the AR support check")
        }

        print("Camera access decision checks passed.")
    }
}
