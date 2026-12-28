import Foundation
import BeamOverCore

enum ShareDetour: Equatable {
    /// The files need a hotspot join, which only the app may do.
    case needsApp(peerKey: String, name: String, reason: String)
    /// Two Apple devices without a shared Wi-Fi and files too large for Bluetooth.
    case airDrop(reason: String)
}

struct DetourNeeded: Error { let detour: ShareDetour }

extension ShareSender: SendHost {
    /// Joining a hotspot needs NEHotspotConfigurationManager and a foreground app.
    func hotspotRoute(owner: String) -> (any HotspotRoute)? { nil }

    func deadEnd(_ end: NoRouteLeft) async -> (error: Error, code: FailureCode) {
        if let error = end.error, error.failureCode == .busy { return (error, .busy) }
        // Without access to the local network the receiver can't reach us either, and no other route may have told.
        var denied = end.error is LocalNetworkDenied
        if !denied, end.triedLan { denied = await LocalNetworkPermission.isDenied() == true }
        let name = end.peer.name
        let reason = denied ? LocalNetworkDenied().localizedDescription : end.triedLan ? NoRouteLeft.notReached(name) : end.noCommonWifi
        if end.leavesRoutesOut {
            return (DetourNeeded(detour: .needsApp(peerKey: end.peerKey, name: name, reason: reason)), .continuedInApp)
        }
        if end.peer.platform != Platform.android { return (DetourNeeded(detour: .airDrop(reason: reason)), .noDirectConnection) }
        if let error = end.error { return (error, .noDirectConnection) }
        let result = RoutePlanner.shared.deadEnd(inputs: end.inputs)
        #if os(macOS)
        return (BeamOverError(L10n.text(result, to: end.peer, needsLocation: ShareDelegation.appNeedsLocation)), .noDirectConnection)
        #else
        return (BeamOverError(L10n.text(result, peer: name)), .noDirectConnection)
        #endif
    }
}
