package app.pocketfoundry.core.system

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Asked for on the screen, seen by the thread that reads. */
class Cancel {
    private val latch = CountDownLatch(1)
    private val cuts = CopyOnWriteArrayList<() -> Unit>()

    val asked get() = latch.count == 0L

    // A read waiting on the network sees no flag: closing its connection is what ends it.
    fun ask() {
        latch.countDown()
        for (cut in cuts) runCatching(cut)
    }

    fun onAsk(cut: () -> Unit): () -> Unit {
        cuts += cut
        if (asked) runCatching(cut)
        return { cuts -= cut }
    }

    fun check() {
        if (asked) throw Cancelled()
    }

    fun sleep(ms: Long) {
        if (latch.await(ms, TimeUnit.MILLISECONDS)) throw Cancelled()
    }

    class Cancelled : IOException("Cancelled")
}

fun InputStream.cancelledBy(cancel: Cancel): InputStream = object : FilterInputStream(this) {
    override fun read(): Int {
        cancel.check()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        cancel.check()
        return super.read(b, off, len)
    }
}
