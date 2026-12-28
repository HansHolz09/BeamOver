package dev.hansholz.beamover.ble

import dev.hansholz.beamover.core.BeamOverProtocol
import java.util.UUID

internal val SERVICE: UUID = UUID.fromString(BeamOverProtocol.SERVICE_UUID)
internal val INFO: UUID = UUID.fromString(BeamOverProtocol.INFO_UUID)
internal val INBOX: UUID = UUID.fromString(BeamOverProtocol.INBOX_UUID)
internal val OUTBOX: UUID = UUID.fromString(BeamOverProtocol.OUTBOX_UUID)
internal val CCCD: UUID = UUID.fromString(BeamOverProtocol.CCCD_UUID)
