package io.github.mgarmash.filex.api

import java.io.IOException

/** A non-2xx filex API answer, with the server's error envelope when it sent one. */
open class FilexApiException(
    val status: Int,
    val code: String,
    message: String,
    val body: String,
) : IOException(message)

class UnauthorizedException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class NotFoundException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class PreconditionFailedException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class TotpRequiredException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class CaptchaRequiredException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)


class PushEndpointRefusedException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class PushKeysInvalidException(
    status: Int,
    code: String,
    message: String,
    body: String,
) : FilexApiException(status, code, message, body)

class PushUnavailableException(
    status: Int,
    code: String,
    message: String,
    body: String,
    val reason: String,
) : FilexApiException(status, code, message, body)

/** A download body whose length is not what the directory listing promised. */
class SizeMismatchException(
    val remote: String,
    val expectedSize: Long,
    val actualSize: Long,
) : IOException(
    "$remote: the server listed $expectedSize bytes but sent $actualSize; the partial download must be discarded",
)
