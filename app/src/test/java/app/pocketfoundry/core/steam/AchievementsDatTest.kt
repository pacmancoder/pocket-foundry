package app.pocketfoundry.core.steam

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AchievementsDatTest {
    @Test
    fun readsRecordsAndCounters() {
        val data = ByteArrayOutputStream()
        val out = DataOutputStream(data)
        out.write(ByteArray(9))
        littleShort(out, 0)
        littleInt(out, 2)
        text(out, "achievement")
        text(out, "automate-this")
        text(out, "produce-achievement")
        text(out, "iron")
        littleLong(out, java.lang.Double.doubleToRawLongBits(12.5))
        littleInt(out, 0)

        val records = AchievementsDat.read(writeTemp(data.toByteArray()))
        assertEquals(2, records.size)
        assertEquals("automate-this", records[0].name)
        assertEquals(12.5, AchievementsDat.counter(records[1])!!, 0.0)
        assertTrue(records[0].payload.isEmpty())
    }

    private fun writeTemp(bytes: ByteArray) =
        kotlin.io.path.createTempFile("achievements", ".dat").toFile().also {
            it.writeBytes(bytes)
            it.deleteOnExit()
        }

    private fun text(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        out.writeByte(bytes.size)
        out.write(bytes)
    }

    private fun littleShort(out: DataOutputStream, value: Int) {
        out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array())
    }

    private fun littleInt(out: DataOutputStream, value: Int) {
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
    }

    private fun littleLong(out: DataOutputStream, value: Long) {
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
    }
}
