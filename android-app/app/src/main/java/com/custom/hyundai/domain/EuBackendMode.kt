package com.custom.hyundai.domain

/**
 * European Hyundai telematics backend mode.
 *
 * - [CLASSIC_SPA]: Classic EU SPA / CCS2 API (`prd.eu-ccapi.hyundai.com:8080`) with `ccsp-*` + `Stamp` headers.
 * - [ONEAPP_CCI]: EU OneApp / CCI backend (`cci-api-eu.hyundai.com`) with Bearer token + X-Fingerprint auth.
 */
enum class EuBackendMode(val wireValue: String, val baseUrl: String) {
    CLASSIC_SPA("CLASSIC_SPA", "https://prd.eu-ccapi.hyundai.com:8080"),
    ONEAPP_CCI("ONEAPP_CCI", "https://cci-api-eu.hyundai.com");

    companion object {
        fun fromWire(raw: String?): EuBackendMode =
            entries.firstOrNull { it.wireValue == raw } ?: CLASSIC_SPA
    }
}
