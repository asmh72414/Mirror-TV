package com.mirrortv.app

import java.io.ByteArrayOutputStream

class MpegTsMuxer {

    companion object {
        private const val TS_SIZE = 188
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x0100
    }

    private var videoCounter = 0
    private var patCounter = 0
    private var pmtCounter = 0

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var tablesSent = false

    @Synchronized
    fun mux(
        data: ByteArray,
        flags: Int,
        presentationTimeUs: Long
    ): ByteArray {

        if (data.isEmpty()) return ByteArray(0)

        val output = ByteArrayOutputStream()

        if (!tablesSent) {
            writeSection(output, PAT_PID, createPat())
            writeSection(output, PMT_PID, createPmt())
            tablesSent = true
        }

        val annexB = normalizeH264(data)

        if (flags and 2 != 0) {
            extractParameterSets(annexB)
            return output.toByteArray()
        }

        if (annexB.isEmpty()) return output.toByteArray()

        val keyFrame = flags and 1 != 0

        if (keyFrame) {
            writeSection(output, PAT_PID, createPat())
            writeSection(output, PMT_PID, createPmt())
        }

        val frame = ByteArrayOutputStream()

        if (keyFrame) {
            sps?.let { frame.write(it) }
            pps?.let { frame.write(it) }
        }

        frame.write(annexB)

        val pts = presentationTimeUs
            .coerceAtLeast(0L) * 90L / 1000L

        val pes = createPes(frame.toByteArray(), pts)

        writePes(output, pes)

        return output.toByteArray()
    }

    private fun normalizeH264(data: ByteArray): ByteArray {
        if (hasStartCode(data)) return data

        val result = ByteArrayOutputStream()
        var offset = 0

        while (offset + 4 <= data.size) {
            val length =
                ((data[offset].toInt() and 255) shl 24) or
                ((data[offset + 1].toInt() and 255) shl 16) or
                ((data[offset + 2].toInt() and 255) shl 8) or
                (data[offset + 3].toInt() and 255)

            if (
                length <= 0 ||
                offset + 4 + length > data.size
            ) {
                return byteArrayOf(0, 0, 0, 1) + data
            }

            result.write(byteArrayOf(0, 0, 0, 1))
            result.write(data, offset + 4, length)
            offset += 4 + length
        }

        return if (result.size() > 0) {
            result.toByteArray()
        } else {
            byteArrayOf(0, 0, 0, 1) + data
        }
    }

    private fun hasStartCode(data: ByteArray): Boolean {
        return data.size >= 4 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 0.toByte() &&
            data[3] == 1.toByte() ||
            data.size >= 3 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 1.toByte()
    }

    private fun extractParameterSets(data: ByteArray) {
        val units = splitNalUnits(data)

        for (unit in units) {
            if (unit.isEmpty()) continue

            when (unit[0].toInt() and 31) {
                7 -> sps = byteArrayOf(0, 0, 0, 1) + unit
                8 -> pps = byteArrayOf(0, 0, 0, 1) + unit
            }
        }
    }

    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var start = -1
        var i = 0

        while (i + 3 < data.size) {
            val prefix = when {
                data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() &&
                data[i + 3] == 1.toByte() -> 4

                data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 1.toByte() -> 3

                else -> 0
            }

            if (prefix > 0) {
                if (start >= 0 && i > start) {
                    result.add(data.copyOfRange(start, i))
                }

                start = i + prefix
                i += prefix
            } else {
                i++
            }
        }

        if (start >= 0 && start < data.size) {
            result.add(data.copyOfRange(start, data.size))
        }

        return result
    }

    private fun createPes(data: ByteArray, pts: Long): ByteArray {
        val out = ByteArrayOutputStream()

        out.write(byteArrayOf(0, 0, 1, 0xE0.toByte()))

        // Zero length is permitted for video PES packets.
        out.write(0)
        out.write(0)

        out.write(0x80)
        out.write(0x80)
        out.write(5)

        writePts(out, pts)
        out.write(data)

        return out.toByteArray()
    }

    private fun writePts(out: ByteArrayOutputStream, pts: Long) {
        val value = pts and 0x1FFFFFFFFL

        out.write(
            0x21 or
            (((value shr 30).toInt() and 7) shl 1)
        )

        out.write((value shr 22).toInt() and 255)

        out.write(
            (((value shr 15).toInt() and 127) shl 1) or 1
        )

        out.write((value shr 7).toInt() and 255)

        out.write(
            (((value and 127).toInt()) shl 1) or 1
        )
    }

    private fun createPat(): ByteArray {
        return addCrc(
            byteArrayOf(
                0x00, 0xB0.toByte(), 0x0D,
                0x00, 0x01, 0xC1.toByte(),
                0x00, 0x00, 0x00, 0x01,
                0xF0.toByte(), 0x00
            )
        )
    }

    private fun createPmt(): ByteArray {
        return addCrc(
            byteArrayOf(
                0x02, 0xB0.toByte(), 0x12,
                0x00, 0x01, 0xC1.toByte(),
                0x00, 0x00, 0xE1.toByte(),
                0x00, 0xF0.toByte(), 0x00,
                0x1B, 0xE1.toByte(), 0x00,
                0xF0.toByte(), 0x00
            )
        )
    }

    private fun addCrc(section: ByteArray): ByteArray {
        var crc = -1

        for (b in section) {
            crc = crc xor ((b.toInt() and 255) shl 24)

            repeat(8) {
                crc = if (crc < 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }

        return section + byteArrayOf(
            (crc ushr 24).toByte(),
            (crc ushr 16).toByte(),
            (crc ushr 8).toByte(),
            crc.toByte()
        )
    }

    private fun writeSection(
        output: ByteArrayOutputStream,
        pid: Int,
        section: ByteArray
    ) {
        val payload = byteArrayOf(0) + section
        writeTsPayload(output, pid, payload, true, nextCounter(pid))
    }

    private fun writePes(
        output: ByteArrayOutputStream,
        pes: ByteArray
    ) {
        var offset = 0
        var first = true

        while (offset < pes.size) {
            val count = minOf(184, pes.size - offset)
            val packet = ByteArray(TS_SIZE) { 0xFF.toByte() }

            packet[0] = 0x47
            packet[1] = (
                (if (first) 0x40 else 0) or
                ((VIDEO_PID shr 8) and 31)
            ).toByte()
            packet[2] = VIDEO_PID.toByte()

            val counter = videoCounter++ and 15

            if (count == 184) {
                packet[3] = (0x10 or counter).toByte()
                System.arraycopy(pes, offset, packet, 4, count)
            } else {
                val adaptationLength = 183 - count

                packet[3] = (0x30 or counter).toByte()
                packet[4] = adaptationLength.toByte()

                if (adaptationLength > 0) {
                    packet[5] = 0
                }

                System.arraycopy(
                    pes,
                    offset,
                    packet,
                    5 + adaptationLength,
                    count
                )
            }

            output.write(packet)
            offset += count
            first = false
        }
    }

    private fun writeTsPayload(
        output: ByteArrayOutputStream,
        pid: Int,
        payload: ByteArray,
        start: Boolean,
        counter: Int
    ) {
        var offset = 0
        var first = start

        while (offset < payload.size) {
            val count = minOf(184, payload.size - offset)
            val packet = ByteArray(TS_SIZE) { 0xFF.toByte() }

            packet[0] = 0x47
            packet[1] = (
                (if (first) 0x40 else 0) or
                ((pid shr 8) and 31)
            ).toByte()
            packet[2] = pid.toByte()

            packet[3] = (0x10 or counter).toByte()

            System.arraycopy(payload, offset, packet, 4, count)

            output.write(packet)
            offset += count
            first = false
        }
    }

    private fun nextCounter(pid: Int): Int {
        return when (pid) {
            PAT_PID -> patCounter++ and 15
            PMT_PID -> pmtCounter++ and 15
            else -> 0
        }
    }

    @Synchronized
    fun reset() {
        videoCounter = 0
        patCounter = 0
        pmtCounter = 0
        sps = null
        pps = null
        tablesSent = false
    }
}
