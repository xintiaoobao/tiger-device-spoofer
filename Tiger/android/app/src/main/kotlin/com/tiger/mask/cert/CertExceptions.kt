package com.tiger.mask.cert

/**
 * Exception thrown when a certificate cannot be parsed from the provided data.
 *
 * @param message description of the parse failure
 * @param cause underlying exception from the certificate factory
 */
class CertParseException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Exception thrown when certificate installation fails due to a tigerd communication error.
 *
 * @param message description of the installation failure
 * @param cause underlying exception
 */
class CertInstallException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
