package com.mirrortv.app

import java.io.ByteArrayOutputStream

class MpegTsMuxer {

    companion object {
        private const val PACKET_SIZE = 188
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x0100
        private const val PROGRAM_NUMBER = 1
        private const val STREAM_ID = 0xE0
    }

    private var continuityCounter = 0
    private var pmtContinuityCounter = 0
    private var patContinuityCounter = 0
    private var pcrBase = 0L
    private var tablesSent = false

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    @Synchronized
    fun mux(
        data: ByteArray,
        flags: Int,
        presentationTimeUs: Long
    ): ByteArray {
        if (data.isEmpty()) return ByteArray(0)

        val output = ByteArrayOutputStream()

        if (!tablesSent) {
            writePackets(output, createPat(), PAT_PID, true)
            writePackets(output, createPmt(), PMT_PID, true)
            tablesSent = true
        }

        val annexB = normalizeH264(data)

        if (flags and 2 != 0) {
            extractParameterSets(annexB)
            return output.toByteArray()
        }

        if (annexB.isEmpty()) return output.toByteArray()

        val payload = ByteArrayOutputStream()

        val currentSps = sps
        val currentPps = pps

        if (isKeyFrame(flags)) {
            if (currentSps != null) payload.write(currentSps)
            if (currentPps != null) payload.write(currentPps)
        }

        payload.write(annexB)

        val pts = presentationTimeUs.coerceAtLeast(0L) * 90L / 1000L

        val pes = createPes(
            payload.toByteArray(),
            pts,
            pts
        )

        writePesPackets(
            output,
            pes,
            pts,
            isKeyFrame(flags)
        )

        return output.toByteArray()
    }

    private fun normalizeH264(data: ByteArray): ByteArray {
        if (
            data.size >= 4 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 0.toByte() &&
            data[3] == 1.toByte()
        ) {
            return data
        }

        if (
            data.size >= 3 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            data[2] == 1.toByte()
        ) {
            return data
        }

        val output = ByteArrayOutputStream()
        var offset = 0

        while (offset + 4 <= data.size) {
            val length =
                ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)

            if (length <= 0 || offset + 4 + length > data.size) {
                return byteArrayOf(
                    0, 0, 0, 1
                ) + data
            }

            output.write(byteArrayOf(0, 0, 0, 1))
            output.write(data, offset + 4, length)

            offset += 4 + length
        }

        return if (output.size() > 0) {
            output.toByteArray()
        } else {
            byteArrayOf(0, 0, 0, 1) + data
        }
    }

    private fun extractParameterSets(data: ByteArray) {
        val units = splitNalUnits(data)

        for (unit in units) {
            if (unit.isEmpty()) continue

            when (unit[0].toInt() and 0x1F) {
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
            val prefix =
                if (
                    data[i] == 0.toByte() &&
                    data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() &&
                    data[i + 3] == 1.toByte()
                ) 4
                else if (
                    data[i] == 0.toByte() &&
                    data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte()
                ) 3
                else 0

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

    private fun isKeyFrame(flags: Int): Boolean {
        return flags and 1 != 0
    }

    private fun createPat(): ByteArray {
        val section = byteArrayOf(
            0x00,
            0xB0.toByte(),
            0x0D,
            0x00,
            0x01,
            0xC1.toByte(),
            0x00,
            0x00,
            0x00,
            0x01,
            0xF0.toByte(),
            0x00
        )

        return appendCrc(section)
    }

    private fun createPmt(): ByteArray {
        val section = byteArrayOf(
            0x02,
            0xB0.toByte(),
            0x12,
            0x00,
            0x01,
            0xC1.toByte(),
            0x00,
            0x00,
            0xE1.toByte(),
            0x00,
            0xF0.toByte(),
            0x00,
            0x1B,
            0xE1.toByte(),
            0x00,
            0xF0.toByte(),
            0x00
        )

        return appendCrc(section)
    }

    private fun appendCrc(section: ByteArray): ByteArray {
        var crc = 0xFFFFFFFF.toInt()

        for (byte in section) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)

            repeat(8) {
                crc = if (crc < 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }

        val result = ByteArray(section.size + 4)
        System.arraycopy(section, 0, result, 0, section.size)

        result[section.size] = (crc ushr 24).toByte()
        result[section.size + 1] = (crc ushr 16).toByte()
        result[section.size + 2] = (crc ushr 8).toByte()
        result[section.size + 3] = crc.toByte()

        return result
    }

    private fun createPes(
        data: ByteArray,
        pts: Long,
        dts: Long
    ): ByteArray {
        val header = ByteArrayOutputStream()

        header.write(byteArrayOf(0, 0, 1, STREAM_ID.toByte()))

        val pesLength = data.size + 13
        header.write((pesLength shr 8) and 0xFF)
        header.write(pesLength and 0xFF)

        header.write(0x84)
        header.write(0xC0)
        header.write(10)

        writeTimestamp(header, 3, pts)
        writeTimestamp(header, 1, dts)

        header.write(data)

        return header.toByteArray()
    }

    private fun writeTimestamp(
        output: ByteArrayOutputStream,
        prefix: Int,
        timestamp: Long
    ) {
        val value = timestamp and 0x1FFFFFFFFL

        output.write(
            (prefix shl 4) or
            (((value shr 30).toInt() and 7) shl 1) or 1
        )

        output.write((value shr 22).toInt() and 0xFF)

        output.write(
            (((value shr 15).toInt() and 0x7F) shl 1) or 1
        )

        output.write((value shr 7).toInt() and 0xFF)

        output.write(
            (((value and 0x7F).toInt()) shl 1) or 1
        )
    }

    private fun writePackets(
        output: ByteArrayOutputStream,
        section: ByteArray,
        pid: Int,
        start: Boolean
    ) {
        val payload = byteArrayOf(0) + section
        var offset = 0
        var first = start

        while (offset < payload.size) {
            val packet = ByteArray(PACKET_SIZE) { 0xFF.toByte() }

            packet[0] = 0x47
            packet[1] = (
                ((if (first) 0x40 else 0) or ((pid shr 8) and 0x1F))
            ).toByte()
            packet[2] = (pid and 0xFF).toByte()
            packet[3] = (0x10 or (if (pid == PAT_PID) patContinuityCounter++ and 0x0F else pmtContinuityCounter++ and 0x0F)).toByte()

            val count = minOf(184, payload.size - offset)

            System.arraycopy(
                payload,
                offset,
                packet,
                4,
                count
            )

            output.write(packet)
            offset += count
            first = false
        }
    }

    private fun writePesPackets(
        output: ByteArrayOutputStream,
        pes: ByteArray,
        pts: Long,
        keyFrame: Boolean
    ) {
        var offset = 0
        var first = true

        while (offset < pes.size) {
            val packet = ByteArray(PACKET_SIZE) { 0xFF.toByte() }

            packet[0] = 0x47
            packet[1] = (
                (if (first) 0x40 else 0) or
                ((VIDEO_PID shr 8) and 0x1F)
            ).toByte()
            packet[2] = (VIDEO_PID and 0xFF).toByte()

            val count = minOf(184, pes.size - offset)

            packet[3] = (
                0x10 or (continuityCounter++ and 0x0F)
            ).toByte()

            System.arraycopy(
                pes,
                offset,
                packet,
                4,
                count
            )

            output.write(packet)

            offset += count
            first = false
        }
    }

    fun reset() {
        continuityCounter = 0
        pmtContinuityCounter = 0
        patContinuityCounter = 0
        tablesSent = false
        sps = null
        pps = null
    }
}
