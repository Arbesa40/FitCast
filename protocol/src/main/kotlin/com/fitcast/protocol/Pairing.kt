package com.fitcast.protocol

import java.security.MessageDigest
import java.security.SecureRandom

// Pairing code and token helpers shared by both apps
object Pairing {
    private val random = SecureRandom()

    // A new random code like "0427" for the TV to display
    fun newCode(): String {
        var bound = 1
        repeat(Protocol.PAIRING_CODE_LENGTH) { bound *= 10 }
        return random.nextInt(bound).toString().padStart(Protocol.PAIRING_CODE_LENGTH, '0')
    }

    // True if [code] has the right shape (exactly N ASCII digits)
    fun isWellFormedCode(code: String): Boolean =
        code.length == Protocol.PAIRING_CODE_LENGTH && code.all { it in '0'..'9' }

    // A new random 128-bit token (32 hex chars) that a receiver gives a successfully paired sender
    fun newToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    // Compares secrets in constant time so response timing doesn't leak how many characters matched
    fun secretsMatch(expected: String, actual: String): Boolean =
        expected.isNotEmpty() &&
            MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
}
