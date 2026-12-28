import Foundation
import BeamOverCore

/// What a sender can offer over one control link.
struct RoutePlan {
    let inputs: RouteInputs
    /// Best first.
    let ladder: [Route]
    /// There are more routes than this process, or this control link, can take.
    let leavesRoutesOut: Bool
    var bluetooth: BluetoothPlan { RoutePlanner.shared.bluetooth(inputs: inputs) }

    /// Over the LAN only LAN and peer-to-peer Wi-Fi are offered: joining a hotspot would cut that very connection. `hotspot`: nil where
    /// this process can't join one. `offered`: routes that did not work.
    @MainActor
    init(_ inputs: RouteInputs, overLan: Bool, hotspot: (any HotspotRoute)?, offered: Set<Route> = []) {
        self.inputs = inputs
        var planned = RoutePlanner.shared.ladder(inputs: inputs)
        if TestSwitches.forcePeerWifi, planned.contains(Route.peerWifi) { planned = [Route.peerWifi] + planned.filter { $0 != Route.peerWifi } }
        planned.removeAll { offered.contains($0) }
        let joins: (Route) -> Bool = { $0 == Route.senderHotspot || $0 == Route.receiverHotspot }
        // If the plan puts the hotspot before Bluetooth, the files are too large to wait for.
        var possible = hotspot == nil ? Array(planned.prefix { !joins($0) }) : planned
        // The join waits for the other transfer, so whatever else there is goes first.
        if hotspot?.isBlocked == true { possible = possible.filter { !joins($0) } + possible.filter(joins) }
        ladder = overLan ? possible.filter { $0 == Route.lan || $0 == Route.peerWifi } : possible
        leavesRoutesOut = ladder.count < planned.count
    }
}
