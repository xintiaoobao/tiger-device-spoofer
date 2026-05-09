package com.tiger.mask.cert

/**
 * Supported certificate encoding formats.
 */
enum class CertFormat {
    /** PEM (Base64 ASCII armor with BEGIN/END markers) */
    PEM,

    /** DER (raw binary ASN.1 encoding) */
    DER;

    companion object {
        /** PEM header marker */
        private const val PEM_HEADER = "-----BEGIN CERTIFICATE-----"

        /**
         * Detect the format of certificate data by inspecting its content.
         *
         * PEM certificates start with "-----BEGIN CERTIFICATE-----" (possibly
         * preceded by whitespace). DER certificates start with ASN.1 SEQUENCE
         * tag (0x30).
         *
         * @param data raw certificate bytes
         * @return detected [CertFormat], defaults to [DER] if ambiguous
         */
        fun detect(data: ByteArray): CertFormat {
            if (data.isEmpty()) return DER

            // Check for PEM: look for the BEGIN CERTIFICATE marker
            val text = try {
                // Only check the first 64 bytes for the header to avoid
                // decoding a large DER blob as text
                val prefix = data.copyOfRange(0, minOf(data.size, 128))
                String(prefix, Charsets.US_ASCII)
            } catch (_: Exception) {
                null
            }

            if (text != null && text.trimStart().startsWith(PEM_HEADER)) {
                return PEM
            }

            // DER: ASN.1 SEQUENCE tag is 0x30
            if (data[0] == 0x30.toByte()) {
                return DER
            }

            // Fallback: try PEM detection on full content for edge cases
            // (e.g., leading whitespace/BOM before PEM header)
            val fullText = try {
                String(data, Charsets.US_ASCII)
            } catch (_: Exception) {
                null
            }

            return if (fullText != null && fullText.contains(PEM_HEADER)) {
                PEM
            } else {
                DER
            }
        }
    }
}
