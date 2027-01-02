package dev.brewkits.kmpworkmanager.utils

/**
 * The message of a parse error quotes what was being parsed, which may hold tokens or personal data.
 * This is the message without that quote, for the log.
 */
internal fun Throwable.messageWithoutInput(): String =
    "${this::class.simpleName}: ${message?.substringBefore("JSON input:")?.trim()}"
