package com.sternpaul.streamguide.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LiveTsStreamTest {
    private var now = 0L
    private val sleeps = ArrayList<Long>()

    /** Packet [n]: every 10th carries the clock, 100 ms apart. */
    private fun packet(n: Int, clockOffset: Long = 0) = ByteArray(188) { (n * 31 + it).toByte() }.also {
        it[0] = 0x47; it[1] = 1; it[2] = 0
        if (n % 10 == 0) {
            val clock = Math.floorMod(n / 10 * 9_000L + clockOffset, 1L shl 33)
            it[3] = 0x30; it[4] = 7; it[5] = 0x10
            it[6] = (clock shr 25).toByte(); it[7] = (clock shr 17).toByte(); it[8] = (clock shr 9).toByte()
            it[9] = (clock shr 1).toByte(); it[10] = ((clock and 1) shl 7).toByte()
        } else { it[3] = 0x10 }
    }
    private fun packets(range: IntRange, clockOffset: Long = 0) =
        ByteArrayOutputStream().also { out -> range.forEach { out.write(packet(it, clockOffset)) } }.toByteArray()

    private inner class Fake(val data: ByteArray, val failure: IOException? = null, val chunk: Int = 1000) : LiveConnection {
        var at = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at == data.size) { now += 10_000; failure?.let { throw it }; return -1 }
            val n = minOf(length, chunk, data.size - at)
            data.copyInto(buffer, offset, at, at + n); at += n
            return n
        }
        override fun close() = Unit
    }

    /** Plays [connections] one after another; further connects are refused. */
    private fun play(vararg connections: LiveConnection, failure: ((Throwable) -> Unit)? = null): ByteArray {
        val queue = ArrayDeque(connections.toList())
        val stream = LiveTsStream({ queue.removeFirstOrNull() ?: throw IOException("refused") }, sleep = { sleeps += it }, clockMs = { now })
        val out = ByteArrayOutputStream(); val buffer = ByteArray(777)
        stream.open()
        try { while (true) { val n = stream.read(buffer, 0, buffer.size); if (n < 0) break; out.write(buffer, 0, n) } }
        catch (error: IOException) { if (failure != null) failure(error) else if (error.message != "refused") throw error }
        return out.toByteArray()
    }

    @Test fun overlapAfterReconnectIsRemovedExactly() {
        assertArrayEquals(packets(0..999), play(Fake(packets(0..504)), Fake(packets(437..999))))
    }
    @Test fun cutInsideAPacketLosesNothingWithOverlap() {
        val cut = packets(0..504).copyOf(504 * 188 + 90)
        assertArrayEquals(packets(0..999), play(Fake(cut, IOException("reset")), Fake(packets(437..999))))
    }
    @Test fun gapContinuesWithTheNewData() {
        assertArrayEquals(packets(0..504) + packets(561..999), play(Fake(packets(0..504)), Fake(packets(561..999))))
    }
    @Test fun socketTimeoutReconnects() {
        assertArrayEquals(packets(0..999), play(Fake(packets(0..504), SocketTimeoutException("timeout")), Fake(packets(437..999))))
    }
    @Test fun clockWrapIsNotAJump() {
        val offset = (1L shl 33) - 500_000
        assertArrayEquals(packets(0..999, offset), play(Fake(packets(0..604, offset)), Fake(packets(500..999, offset))))
    }
    @Test fun unrelatedClockEndsTheStream() {
        assertArrayEquals(packets(0..504), play(Fake(packets(0..504)), Fake(packets(0..99, 90_000L * 3600))))
    }
    @Test fun repeatingClipDoesNotLoopForever() {
        val clips = Array(50) { Fake(packets(0..99)) }
        assertArrayEquals(packets(0..99), play(*clips))
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L), sleeps)
    }
    @Test fun givesUpWithTheLastErrorAfterBackingOff() {
        var seen: Throwable? = null
        assertArrayEquals(packets(0..504), play(Fake(packets(0..504)), failure = { seen = it }))
        assertEquals("refused", seen?.message)
    }
    @Test fun channelSwitchIsNotRetried() {
        assertThrows(InterruptedIOException::class.java) {
            play(Fake(packets(0..504), InterruptedIOException("interrupted")), Fake(packets(437..999)))
        }
    }
    @Test fun leadingGarbageIsAligned() {
        assertArrayEquals(packets(0..99), play(Fake(ByteArray(50) { 1 } + packets(0..99)), failure = {}))
    }
    @Test fun otherFormatsPassThroughOnce() {
        val data = ByteArray(5_000) { (it % 50).toByte() }
        assertArrayEquals(data, play(Fake(data), Fake(data)))
        assertArrayEquals(byteArrayOf(1, 2), play(Fake(byteArrayOf(1, 2)), Fake(data)))
    }
}
