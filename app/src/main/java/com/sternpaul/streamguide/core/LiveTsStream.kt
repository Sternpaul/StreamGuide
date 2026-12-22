package com.sternpaul.streamguide.core

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/** One open connection to a live stream. */
interface LiveConnection {
    /** Bytes read, or -1 once the server closed the stream. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/**
 * A live MPEG-TS stream that survives dropped connections. The player would otherwise play its
 * buffer empty, throw it away and start over; this reconnects while the buffer is still playing
 * and continues the same byte stream. Streams that are not MPEG-TS pass through untouched.
 *
 * Used from the player's loading thread only.
 */
class LiveTsStream(
    private val connect: () -> LiveConnection,
    private val onReconnect: (reason: String) -> Unit = {},
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private enum class Mode { UNDECIDED, TS, RAW }

    private var connection: LiveConnection? = null
    private var mode = Mode.UNDECIDED
    private val input = ByteArray(32 * 1024)
    private var inputSize = 0
    private val output = ByteQueue()
    private val splicer = TsSplicer()
    private var ended = false
    private var attempts = 0
    private var connectedAtMs = 0L
    private var delivered = false

    /** The first connection; its failure is the caller's to handle. */
    fun open() { connection = connect(); connectedAtMs = clockMs() }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (output.size > 0) return output.read(buffer, offset, length)
            if (ended) return -1
            if (mode == Mode.RAW) return connection?.read(buffer, offset, length) ?: -1
            fill()
        }
    }

    fun close() { val open = connection; connection = null; open?.close() }

    private fun fill() {
        val current = connection ?: throw InterruptedIOException("closed")
        val count = try {
            current.read(input, inputSize, input.size - inputSize)
        } catch (error: IOException) {
            if (mode == Mode.UNDECIDED || wasCancelled(error)) throw error
            reconnect(error)
            return
        }
        if (count < 0) {
            if (mode == Mode.UNDECIDED) { output.write(input, 0, inputSize); inputSize = 0; ended = true } else reconnect(null)
            return
        }
        inputSize += count
        if (mode == Mode.UNDECIDED && !decide()) return
        if (mode == Mode.TS) splice()
    }

    private fun decide(): Boolean {
        if (inputSize < TsPacket.SIZE * 4) return false
        val start = (0 until TsPacket.SIZE).firstOrNull { at -> (0..2).all { input[at + it * TsPacket.SIZE] == TsPacket.SYNC } }
        if (start == null) { mode = Mode.RAW; output.write(input, 0, inputSize); inputSize = 0 } else mode = Mode.TS
        return true
    }

    private fun splice() {
        var at = 0
        while (inputSize - at >= TsPacket.SIZE) {
            if (input[at] != TsPacket.SYNC) { at++; continue }
            if (!splicer.packet(input, at, output)) { ended = true; inputSize = 0; return }
            at += TsPacket.SIZE
        }
        // Only whole packets are passed on, so a connection cut mid-packet leaves no debris.
        input.copyInto(input, 0, at, inputSize)
        inputSize -= at
        if (output.size > 0) delivered = true
    }

    private fun reconnect(first: IOException?) {
        var cause = first
        // Only a connection that carried new video for a while earns a fresh set of attempts;
        // a server that keeps hanging up must not be hammered.
        if (delivered && clockMs() - connectedAtMs >= STABLE_MS) attempts = 0
        delivered = false
        inputSize = 0
        while (true) {
            close()
            if (attempts >= RETRY_DELAYS_MS.size) { if (cause != null) throw cause; ended = true; return }
            val wait = RETRY_DELAYS_MS[attempts++]
            try {
                if (wait > 0) sleep(wait)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("cancelled")
            }
            try {
                connection = connect()
            } catch (error: IOException) {
                if (wasCancelled(error)) throw error
                cause = error
                continue
            }
            connectedAtMs = clockMs()
            splicer.reconnected()
            onReconnect(if (first == null) "the server closed the stream" else first.message ?: first.javaClass.simpleName)
            return
        }
    }

    /** Switching channels interrupts the loading thread. A socket timeout has the same base type but is a real drop. */
    private fun wasCancelled(error: IOException): Boolean =
        Thread.currentThread().isInterrupted || generateSequence<Throwable>(error) { it.cause }.take(8).toList().let { chain ->
            chain.none { it is SocketTimeoutException } && chain.any { it is InterruptedIOException && it.message != "timeout" }
        }

    private companion object {
        const val STABLE_MS = 5_000L
        val RETRY_DELAYS_MS = longArrayOf(0, 500, 1_000, 2_000, 4_000)
    }
}

internal object TsPacket {
    const val SIZE = 188
    const val SYNC: Byte = 0x47
    private const val PCR_RANGE = 1L shl 33

    fun pid(data: ByteArray, at: Int): Int = ((data[at + 1].toInt() and 0x1F) shl 8) or (data[at + 2].toInt() and 0xFF)

    /** The stream clock carried by this packet in 90 kHz ticks, or -1. */
    fun clock(data: ByteArray, at: Int): Long {
        val hasAdaptation = data[at + 3].toInt() and 0x20 != 0
        if (!hasAdaptation || (data[at + 4].toInt() and 0xFF) < 7 || data[at + 5].toInt() and 0x10 == 0) return -1
        fun byte(index: Int) = (data[at + index].toInt() and 0xFF).toLong()
        return (byte(6) shl 25) or (byte(7) shl 17) or (byte(8) shl 9) or (byte(9) shl 1) or (byte(10) shr 7)
    }

    /** Ticks from [from] to [to], negative if [to] is earlier; the clock wraps every 26.5 hours. */
    fun ticksBetween(from: Long, to: Long): Long {
        val forward = Math.floorMod(to - from, PCR_RANGE)
        return if (forward >= PCR_RANGE / 2) forward - PCR_RANGE else forward
    }
}

/**
 * Joins a new connection to where the previous one broke off, using the stream's own clock.
 * Servers usually send the last few seconds again on connecting; those packets are dropped up
 * to the exact one received last, so the player sees one uninterrupted stream.
 */
internal class TsSplicer {
    private enum class State { PASSING, JOINING, SKIPPING, COUNTING }

    private var state = State.PASSING
    private var clockPid = -1
    private var lastClock = -1L
    private var sinceClock = 0
    private var toCount = 0
    private val held = ByteQueue()

    fun reconnected() { held.clear(); state = if (lastClock < 0) State.PASSING else State.JOINING }

    /** Returns false when the new connection is a different stream that cannot be continued. */
    fun packet(data: ByteArray, at: Int, output: ByteQueue): Boolean {
        val clock = TsPacket.clock(data, at).takeIf { clockPid < 0 || TsPacket.pid(data, at) == clockPid } ?: -1L
        when (state) {
            State.PASSING -> pass(data, at, clock, output)
            State.JOINING -> {
                if (clock < 0) {
                    held.write(data, at, TsPacket.SIZE)
                    return held.size < MAX_HELD_BYTES
                }
                val ahead = TsPacket.ticksBetween(lastClock, clock)
                if (ahead > MAX_JUMP_TICKS || ahead < -MAX_JUMP_TICKS) return false
                if (ahead > 0) {
                    held.moveTo(output)
                    pass(data, at, clock, output)
                } else {
                    held.clear()
                    skip(data, at, clock, output)
                }
            }
            State.SKIPPING -> skip(data, at, clock, output)
            State.COUNTING -> if (toCount > 0) toCount-- else pass(data, at, clock, output)
        }
        return true
    }

    private fun skip(data: ByteArray, at: Int, clock: Long, output: ByteQueue) {
        state = State.SKIPPING
        if (clock < 0) return
        val ahead = TsPacket.ticksBetween(lastClock, clock)
        // The packets after this one were received too, up to the point of the break.
        if (ahead == 0L) { toCount = sinceClock; state = State.COUNTING }
        else if (ahead > 0) pass(data, at, clock, output)
    }

    private fun pass(data: ByteArray, at: Int, clock: Long, output: ByteQueue) {
        state = State.PASSING
        if (clock >= 0) { clockPid = TsPacket.pid(data, at); lastClock = clock; sinceClock = 0 } else sinceClock++
        output.write(data, at, TsPacket.SIZE)
    }

    private companion object {
        const val MAX_HELD_BYTES = 2 * 1024 * 1024
        const val MAX_JUMP_TICKS = 30L * 90_000
    }
}

internal class ByteQueue {
    private var data = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0
    val size: Int get() = end - start

    fun clear() { start = 0; end = 0 }
    fun write(source: ByteArray, offset: Int, length: Int) {
        if (end + length > data.size) {
            val target = if (size + length > data.size) ByteArray(maxOf(data.size * 2, size + length)) else data
            data.copyInto(target, 0, start, end)
            end -= start; start = 0; data = target
        }
        source.copyInto(data, end, offset, offset + length)
        end += length
    }
    fun read(target: ByteArray, offset: Int, length: Int): Int {
        val count = minOf(length, size)
        data.copyInto(target, offset, start, start + count)
        start += count
        if (start == end) clear()
        return count
    }
    fun moveTo(other: ByteQueue) { other.write(data, start, size); clear() }
}
