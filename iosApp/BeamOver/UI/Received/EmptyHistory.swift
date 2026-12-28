import SwiftUI

struct EmptyHistory: View {
    var body: some View {
        ContentUnavailableView {
            Label { Text("Received", comment: "Section title: the history of received texts and files") } icon: { Image(systemName: "tray") }
        } description: {
            Text("Texts and files you receive appear here.")
        }
        .padding(.top, 80)
    }
}
