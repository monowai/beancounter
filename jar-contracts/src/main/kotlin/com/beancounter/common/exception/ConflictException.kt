package com.beancounter.common.exception

/**
 * The request conflicts with what is already saved - returns HTTP 409.
 * The message is shown to the user.
 */
class ConflictException(
    message: String
) : RuntimeException(message)