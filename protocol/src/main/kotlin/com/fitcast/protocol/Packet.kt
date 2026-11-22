package com.fitcast.protocol

class Packet(
    var typeCode: Int = 0,
    var flags: Int = 0,
    var ptsUs: Long = 0L,
    var payload: ByteArray = EMPTY,
    var length: Int = 0,
) {
    val type: PacketType? get() = PacketType.fromCode(typeCode)

    val isKeyFrame: Boolean get() = PacketFlags.has(flags, PacketFlags.KEY_FRAME)

    fun payloadCopy(): ByteArray = payload.copyOf(length)

    internal fun ensureCapacity(size: Int) {
        if (payload.size < size) {
            val newSize = maxOf(size, minOf(Protocol.MAX_PAYLOAD_SIZE, payload.size + (payload.size shr 1)))
            payload = ByteArray(newSize)
        }
    }

    override fun toString(): String {
        val typeName = type?.name ?: "0x" + typeCode.toString(16).padStart(2, '0')
        val flagsHex = "0x" + flags.toString(16).padStart(2, '0')
        return "Packet(type=$typeName, flags=$flagsHex, ptsUs=$ptsUs, length=$length)"
    }

    companion object {
        val EMPTY: ByteArray = ByteArray(0)
    }
}
