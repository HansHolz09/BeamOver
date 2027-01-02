import SwiftUI

struct Notice: View {
    var symbol: String
    var text: String
    var action: String? = nil
    var perform: () -> Void = {}

    var body: some View {
        HStack(spacing: 14) {
            Image(systemName: symbol).font(.title2).foregroundStyle(.tint)
            Text(text).font(.subheadline)
            Spacer(minLength: 0)
            if let action { Button(action, action: perform).glassButton() }
        }
        .padding(16)
        .background(Color.cardBackground, in: .rect(cornerRadius: Corner.card))
    }
}
