import SwiftUI
import WidgetKit
import AppIntents

@main
struct BeamOverControlsBundle: WidgetBundle {
    var body: some Widget {
        OpenBeamOverControl()
    }
}

struct OpenBeamOverControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: "dev.hansholz.beamover.controls.open") {
            ControlWidgetButton(action: OpenBeamOverIntent()) {
                // Controls only show symbol images; a plain image would be dropped.
                Label(String("BeamOver"), image: "BeamOverSymbol")
            }
        }
        .displayName(LocalizedStringResource("BeamOver", comment: "Name of the Control Center control; the app's name"))
        .description("Opens BeamOver so you can receive right away.")
    }
}
