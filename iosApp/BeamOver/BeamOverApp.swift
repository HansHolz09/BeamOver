import SwiftUI
import WidgetKit

@main
struct BeamOverApp: App {
    @State private var engine = BeamOverEngine()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // Control Center keeps its own render of the control: without this an updated icon doesn't show.
        if #available(iOS 18.0, *) { ControlCenter.shared.reloadAllControls() }
    }

    var body: some Scene {
        WindowGroup {
            ZStack {
                if engine.identity.asksForName {
                    NameQuestion().transition(.opacity)
                } else {
                    ContentView().transition(.opacity)
                }
            }
                .environment(engine)
                .onOpenURL { _ in engine.importSharedContent() }
                #if DEBUG
                .task { TestSend.runIfRequested(engine: engine) }
                .task { DustPreview.runIfRequested(engine: engine) }
                .task { PreviewUi.runIfRequested(engine: engine) }
                #endif
        }
        .onChange(of: scenePhase) { _, phase in
            switch phase {
            case .active:
                Feedback.inFront = true
                engine.readStorageAgain()
                engine.importSharedContent()
                goOnline()
            case .background:
                Feedback.inFront = false
                if !engine.isBusy { engine.ble.deactivate() }
                engine.lan.setForeground(false)
                engine.localSend.enteredBackground()
            default:
                break
            }
        }
        .onChange(of: engine.identity.asksForName) { if scenePhase == .active { goOnline() } }
    }

    /// Bluetooth and the local network make iOS ask for access, so they wait until the user has answered the
    /// question for a name.
    private func goOnline() {
        guard !engine.identity.asksForName else { return }
        engine.ble.activate()
        engine.lan.setForeground(true)
        LocalNetworkPermission.requestIfNeeded()
        engine.localSend.becameActive()
    }
}
