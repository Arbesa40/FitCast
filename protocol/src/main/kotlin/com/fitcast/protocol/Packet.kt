package com.fitcast.protocol

// A single framed packet
class Packet(
    // Raw type code from the wire (0–255)
    var typeCode: Int = 0,
    var flags: Int = 0,
    var ptsUs: Long = 0L,
    var payload: ByteArray = EMPTY,
    var length: Int = 0,
) {
    // The packet type, or null if this build does not recognise [typeCode] (sent by a newer peer)
    val type: PacketType? get() = PacketType.fromCode(typeCode)

    val isKeyFrame: Boolean get() = PacketFlags.has(flags, PacketFlags.KEY_FRAME)

    // Copies the valid payload bytes into a new, exactly sized array
    fun payloadCopy(): ByteArray = payload.copyOf(length)

    // Makes sure [payload] can hold [size] bytes, growing it (with headroom) if needed
    internal fun ensureCapacity(size: Int) {
        if (payload.size < size) {
            // Grow by 1.5x so a slowly increasing frame size doesn't reallocate every frame.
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
