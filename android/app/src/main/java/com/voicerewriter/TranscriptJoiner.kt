package com.voicerewriter

/**
 * Joins the text of a take that was transcribed in pieces ([LiveTranscriber]). Free of Android
 * types so it runs in JVM tests.
 */
object TranscriptJoiner {
    fun join(pieces: List<String>): String =
        pieces.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
}
