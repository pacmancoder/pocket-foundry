package app.pocketfoundry.core.steam

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Factorio's account-wide vanilla achievement progress file. */
internal object AchievementsDat {
    data class Record(val type: String, val name: String, val payload: ByteArray)

    private val PAYLOAD_SIZES = mapOf(
        "achievement" to 0,
        "build-entity-achievement" to 4,
        "change-surface-achievement" to 1,
        "combat-robot-count-achievement" to 4,
        "complete-objective-achievement" to 0,
        "construct-with-robots-achievement" to 8,
        "create-platform-achievement" to 4,
        "deconstruct-with-robots-achievement" to 4,
        "deliver-by-robots-achievement" to 4,
        "deplete-resource-achievement" to 4,
        "destroy-cliff-achievement" to 4,
        "dont-build-entity-achievement" to 5,
        "dont-craft-manually-achievement" to 4,
        "dont-kill-manually-achievement" to 2,
        "dont-research-before-researching-achievement" to 2,
        "dont-use-entity-in-energy-production-achievement" to 8,
        "equip-armor-achievement" to 4,
        "group-attack-achievement" to 4,
        "kill-achievement" to 8,
        "module-transfer-achievement" to 4,
        "place-equipment-achievement" to 4,
        "player-damaged-achievement" to 5,
        "produce-achievement" to 8,
        "produce-per-hour-achievement" to 8,
        "research-achievement" to 0,
        "research-with-science-pack-achievement" to 4,
        "shoot-achievement" to 4,
        "space-connection-distance-traveled-achievement" to 4,
        "train-path-achievement" to 8,
        "use-entity-in-energy-production-achievement" to 5,
        "use-item-achievement" to 4,
    )

    private val DOUBLE_TYPES = setOf(
        "kill-achievement",
        "produce-achievement",
        "produce-per-hour-achievement",
        "train-path-achievement",
    )

    private class Reader(data: ByteArray) {
        private val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        fun bytes(size: Int): ByteArray {
            if (size < 0 || size > input.remaining()) throw IOException("achievements.dat ends early")
            return ByteArray(size).also(input::get)
        }

        fun u16() = bytes(2).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff }
        fun u32() = bytes(4).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffff_ffffL }

        fun text(): String {
            val size = bytes(1)[0].toInt() and 0xff
            return bytes(size).toString(Charsets.US_ASCII)
        }

        fun remaining() = input.remaining()
    }

    fun read(file: File): List<Record> {
        if (!file.isFile) return emptyList()
        val reader = Reader(file.readBytes())
        reader.bytes(9)
        repeat(reader.u16()) {
            reader.text()
            repeat(reader.u16()) {
                reader.text()
                reader.u16()
            }
        }
        val records = ArrayList<Record>()
        repeat(reader.u32().toInt()) {
            val type = reader.text()
            val size = PAYLOAD_SIZES[type] ?: throw IOException("Unknown achievement type $type")
            records += Record(type, reader.text(), reader.bytes(size))
        }
        repeat(reader.u32().toInt()) { reader.u16() }
        if (reader.remaining() != 0) throw IOException("Unexpected data after achievements.dat")
        return records
    }

    fun counter(record: Record): Double? {
        val input = ByteBuffer.wrap(record.payload).order(ByteOrder.LITTLE_ENDIAN)
        return when {
            record.type in DOUBLE_TYPES && record.payload.size >= 8 -> input.double
            record.type == "construct-with-robots-achievement" && record.payload.size >= 4 ->
                (input.int.toLong() and 0xffff_ffffL).toDouble()
            record.payload.size == 4 -> (input.int.toLong() and 0xffff_ffffL).toDouble()
            else -> null
        }
    }
}
