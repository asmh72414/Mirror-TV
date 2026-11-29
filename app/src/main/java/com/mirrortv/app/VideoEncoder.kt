package com.mirrortv.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val onEncodedData: (ByteArray, Int, Long) -> Unit
) : Closeable {

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    private val running = AtomicBoolean(false)

    companion object {
        private const val MIME_TYPE = "video/avc"
        private const val FRAME_RATE = 30
        private const val I_FRAME_INTERVAL = 2
    }

    @Synchronized
    fun start(): Surface {
        check(codec == null) {
            "Encoder already started"
        }

        val format = MediaFormat.createVideoFormat(
            MIME_TYPE,
            width,
            height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(
                MediaFormat.KEY_BIT_RATE,
                calculateBitRate()
            )
            setInteger(
                MediaFormat.KEY_FRAME_RATE,
                FRAME_RATE
            )
            setInteger(
                MediaFormat.KEY_I_FRAME_INTERVAL,
                I_FRAME_INTERVAL
            )
        }

        val encoder = MediaCodec.createEncoderByType(MIME_TYPE)

        try {
            encoder.configure(
                format,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )

            inputSurface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            running.set(true)

            drainThread = Thread {
                drainEncoder(encoder)
            }.apply {
                name = "MirrorTV-H264-Encoder"
                start()
            }

            return inputSurface!!

        } catch (error: Exception) {
            running.set(false)

            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }

            inputSurface = null

            try {
                encoder.release()
            } catch (_: Exception) {
            }

            throw error
        }
    }

    private fun calculateBitRate(): Int {
        val pixels = width.toLong() * height.toLong()

        return (pixels * FRAME_RATE / 8L)
            .coerceIn(1_000_000L, 8_000_000L)
            .toInt()
    }

    private fun drainEncoder(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()

        while (running.get()) {
            try {
                val index = encoder.dequeueOutputBuffer(info, 10_000)

                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        continue
                    }

                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outputFormat = encoder.outputFormat

                        sendCodecConfiguration(
                            outputFormat.getByteBuffer("csd-0"),
                            info.presentationTimeUs
                        )

                        sendCodecConfiguration(
                            outputFormat.getByteBuffer("csd-1"),
                            info.presentationTimeUs
                        )
                    }

                    index >= 0 -> {
                        try {
                            val buffer = encoder.getOutputBuffer(index)

                            if (buffer != null && info.size > 0) {
                                val data = ByteArray(info.size)
                                val duplicate = buffer.duplicate()

                                duplicate.position(info.offset)
                                duplicate.limit(info.offset + info.size)
                                duplicate.get(data)

                                onEncodedData(
                                    data,
                                    info.flags,
                                    info.presentationTimeUs
                                )
                            }
                        } finally {
                            encoder.releaseOutputBuffer(index, false)
                        }
                    }
                }

            } catch (_: Exception) {
                running.set(false)
            }
        }
    }

    private fun sendCodecConfiguration(
        buffer: java.nio.ByteBuffer?,
        presentationTimeUs: Long
    ) {
        if (buffer == null) return

        val duplicate = buffer.duplicate()
        val data = ByteArray(duplicate.remaining())

        duplicate.get(data)

        if (data.isNotEmpty()) {
            onEncodedData(
                data,
                MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                presentationTimeUs
            )
        }
    }

    @Synchronized
    override fun close() {
        running.set(false)

        try {
            drainThread?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        drainThread = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }

        inputSurface = null

        try {
            codec?.stop()
        } catch (_: Exception) {
        }

        try {
            codec?.release()
        } catch (_: Exception) {
        }

        codec = null
    }
}
