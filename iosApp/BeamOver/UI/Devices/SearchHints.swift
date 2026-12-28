import SwiftUI

struct NothingToFindHint: View {
    var body: some View {
        Label("Without Bluetooth and a local network, BeamOver can't find any devices.", systemImage: "antenna.radiowaves.left.and.right.slash")
            .font(.subheadline)
            .foregroundStyle(.secondary)
            .padding(.vertical, 8)
    }
}

struct LookingHint: View {
    var body: some View {
        HStack(spacing: 16) {
            RadarView().frame(width: 72, height: 72)
            VStack(alignment: .leading, spacing: 2) {
                Text("Looking for devices …").font(.headline)
                Text("Open BeamOver on the other device.").font(.subheadline).foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 8)
    }
}
