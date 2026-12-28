package dev.hansholz.beamover.localsend

/**
 * Constants of the LocalSend protocol, version 2 (https://github.com/localsend/protocol).
 *
 * BeamOver talks to every peer that speaks some 2.x: LocalSend 1.9–1.14 (2.0), 1.15–1.17 (2.1, Dart)
 * and 1.18–1.19 (2.2, Rust). They only differ in additions, so nothing has to be negotiated.
 * Version 1 (LocalSend up to 1.8) is ignored.
 */
object LocalSend {
    const val PROTOCOL_VERSION = "2.2"

    /** What a peer speaks that does not say: LocalSend 1.17 treats a missing version as protocol 1.0. */
    const val LEGACY_VERSION = "1.0"

    /** Default port of both the HTTP(S) server and the multicast group. Users can change it. */
    const val DEFAULT_PORT = 53317

    const val SCHEME_HTTP = "http"
    const val SCHEME_HTTPS = "https"

    const val PATH_REGISTER = "/api/localsend/v2/register"
    const val PATH_INFO = "/api/localsend/v2/info"
    const val PATH_PREPARE_UPLOAD = "/api/localsend/v2/prepare-upload"
    const val PATH_UPLOAD = "/api/localsend/v2/upload"
    const val PATH_CANCEL = "/api/localsend/v2/cancel"

    /** LocalSend ≤ 1.17 probes hosts with `GET /api/localsend/v1/info?fingerprint=` during its subnet scan. */
    const val PATH_INFO_V1 = "/api/localsend/v1/info"

    /** LocalSend ≤ 1.17 also serves register under v1; old peers may answer announcements there. */
    const val PATH_REGISTER_V1 = "/api/localsend/v1/register"

    /** True for peers BeamOver can talk to: any protocol version with major number 2 or higher. */
    fun speaksV2(version: String?): Boolean {
        val major = version?.substringBefore('.')?.trim()?.toIntOrNull() ?: return false
        return major >= 2
    }
}
