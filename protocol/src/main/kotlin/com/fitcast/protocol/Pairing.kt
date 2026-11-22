package com.fitcast.protocol

import java.security.MessageDigest
import java.security.SecureRandom

object Pairing {
    private val random = SecureRandom()

    fun newCode(): String {
        var bound = 1
        repeat(Protocol.PAIRING_CODE_LENGTH) { bound *= 10 }
        return random.nextInt(bound).toString().padStart(Protocol.PAIRING_CODE_LENGTH, '0')
    }

    fun isWellFormedCode(code: String): Boolean =
        code.length == Protocol.PAIRING_CODE_LENGTH && code.all { it in '0'..'9' }

    fun newToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    // Constant time compare so timing does not leak matching characters
    fun secretsMatch(expected: String, actual: String): Boolean =
        expected.isNotEmpty() &&
            MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
}
