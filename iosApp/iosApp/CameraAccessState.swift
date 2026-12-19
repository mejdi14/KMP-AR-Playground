import AVFoundation

enum CameraAccessState: Equatable {
    case checking
    case unsupported
    case needsPermission
    case requesting
    case retryPermission
    case authorized
    case denied
    case restricted

    init(supportsWorldTracking: Bool, authorization: AVAuthorizationStatus, requestCompleted: Bool = false) {
        guard supportsWorldTracking else {
            self = .unsupported
            return
        }

        switch authorization {
        case .notDetermined:
            self = requestCompleted ? .retryPermission : .needsPermission
        case .authorized:
            self = .authorized
        case .denied:
            self = .denied
        case .restricted:
            self = .restricted
        @unknown default:
            self = .restricted
        }
    }
}
