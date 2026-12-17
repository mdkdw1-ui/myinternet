package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.23 화면·알림 숫자 표기 검증. */
class SpeedFormatTest {

    @Test
    fun bytesUsesReadableUnits() {
        assertEquals("0 B", SpeedFormat.bytes(0))
        assertEquals("512 B", SpeedFormat.bytes(512))
        assertEquals("1 KB", SpeedFormat.bytes(1024))
        assertEquals("1.5 KB", SpeedFormat.bytes(1536))
        assertEquals("1 MB", SpeedFormat.bytes(1024L * 1024L))
        assertEquals("2.5 MB", SpeedFormat.bytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("1 GB", SpeedFormat.bytes(1024L * 1024L * 1024L))
    }

    @Test
    fun bytesNeverShowsNegative() {
        assertEquals("0 B", SpeedFormat.bytes(-10))
    }

    @Test
    fun rateAppendsPerSecond() {
        assertEquals("1.5 KB/s", SpeedFormat.rate(1536))
        assertEquals("0 B/s", SpeedFormat.rate(0))
    }

    @Test
    fun latencyFormatsAndHidesUnmeasured() {
        assertEquals("—", SpeedFormat.latency(0))
        assertEquals("—", SpeedFormat.latency(-1))
        assertEquals("58ms", SpeedFormat.latency(58))
        assertEquals("1.5s", SpeedFormat.latency(1500))
        assertEquals("10s+", SpeedFormat.latency(12_000))
    }

    @Test
    fun qualityBucketsAreOrdered() {
        assertEquals(LatencyQuality.UNKNOWN, SpeedFormat.qualityOf(0))
        assertEquals(LatencyQuality.EXCELLENT, SpeedFormat.qualityOf(40))
        assertEquals(LatencyQuality.GOOD, SpeedFormat.qualityOf(81))
        assertEquals(LatencyQuality.FAIR, SpeedFormat.qualityOf(151))
        assertEquals(LatencyQuality.POOR, SpeedFormat.qualityOf(700))
        assertEquals(LatencyQuality.BAD, SpeedFormat.qualityOf(701))
    }

    @Test
    fun durationUsesMinutesAndHours() {
        assertEquals("0초", SpeedFormat.duration(400))
        assertEquals("1분 15초", SpeedFormat.duration(75_000))
        assertEquals("2시간 3분", SpeedFormat.duration(((2 * 3600) + (3 * 60)) * 1000L))
    }

    @Test
    fun qualityLabelsAreNonEmpty() {
        for (q in LatencyQuality.values()) {
            assertTrue(q.label.isNotEmpty())
            assertTrue(q.colorHex.startsWith("#"))
        }
    }
}
