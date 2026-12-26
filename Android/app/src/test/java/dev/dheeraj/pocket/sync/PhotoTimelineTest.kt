package dev.dheeraj.pocket.sync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PhotoTimelineTest {
    private val utc = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 26)
    private fun stamp(daysAgo: Long) = today.minusDays(daysAgo).atStartOfDay(utc).toInstant().toEpochMilli()

    @Test fun offsetsRoundTripAcross150kItemsInEitherDirection() {
        val days = List(3000) { i -> stamp(i.toLong()) to if (i % 2 == 0) 97 else 3 }
        for (columns in 2..7) {
            val timeline = PhotoTimeline(columns, 150_000, if (columns % 2 == 0) days else days.asReversed(),
                months = columns >= 5, zone = utc)
            var expected = 0
            for (row in 0 until timeline.rows) {
                val group = timeline.group(row)
                assertEquals(expected, timeline.start(row))
                repeat(group.plan.size(row - group.row)) {
                    assertEquals(row, timeline.rowOf(expected++))
                }
            }
            assertEquals(150_000, expected)
            assertEquals(timeline.rows - 1, timeline.rowOf(149_999))
        }
    }

    @Test fun aShortDayNeverBorrowsPhotosFromTheNextDay() {
        val days = listOf(stamp(0) to 5, stamp(1) to 1, stamp(2) to 2, 0L to 1)
        val timeline = PhotoTimeline(3, 9, days, zone = utc)
        assertEquals(listOf(0, 3, 5, 6, 8), (0 until timeline.rows).map(timeline::start))
        assertTrue(timeline.group(0).plan.feature(0))
        assertFalse(timeline.group(2).plan.feature(0))
        assertEquals(0L, timeline.group(4).stamp)
        val dense = PhotoTimeline(5, 9, days, months = true, zone = utc)
        assertEquals(3, dense.rows)
        assertEquals(8, dense.start(2))
        assertEquals(stamp(0), dense.group(1).stamp)
    }

    @Test fun pinchAnchorsTheCellUnderTheFingersIncludingTheOpeningMosaic() {
        val grid = MosaicPlan(3, 8)
        assertEquals(0, grid.itemAt(0, .2f, .8f))
        assertEquals(1, grid.itemAt(0, .9f, .25f))
        assertEquals(2, grid.itemAt(0, .9f, .75f))
        assertEquals(5, grid.itemAt(1, .95f, .5f))
        assertEquals(7, grid.itemAt(2, 1f, 1f))
    }

    @Test fun aCatalogRevisionBetweenReadsKeepsEveryItemReachable() {
        val grid = PhotoTimeline(3, 13, listOf(stamp(0) to 12), zone = utc)
        assertNull(grid.group(0).stamp)
        assertEquals(12, grid.start(grid.rowOf(12)))
        val empty = PhotoTimeline(3, 0, emptyList())
        assertEquals(0, empty.rows)
        assertEquals(0, empty.start(0))
        assertEquals(0, empty.rowOf(3))
    }

    @Test fun headingsAndSearchGroupsUseLocalCalendarDays() {
        val zone = ZoneId.of("Asia/Kolkata")
        fun item(index: Int, iso: String) = MediaTile(MediaEntry(index.toString(), "IMG.jpg", "photo", 4096,
            Instant.parse(iso).toEpochMilli()))
        val tiles = listOf(item(0, "2026-12-25T18:31:00Z"), item(1, "2026-12-25T18:30:00Z"),
            item(2, "2026-12-25T18:29:00Z"))
        val days = photoDays(tiles, zone)
        assertEquals(listOf(2, 1), days.map { it.second })
        assertEquals("Today", photoHeading(days[0].first, false, zone, today, Locale.ENGLISH))
        assertEquals("Yesterday", photoHeading(days[1].first, false, zone, today, Locale.ENGLISH))
        assertEquals("December 2026", photoHeading(days[0].first, true, zone, today, Locale.ENGLISH))
        assertEquals("Undated", photoHeading(0, false, zone, today, Locale.ENGLISH))
    }
}
