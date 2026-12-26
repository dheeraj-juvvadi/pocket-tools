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

    private fun photo(index: Int, rating: Int? = null, shape: String? = null,
                      name: String = "IMG_$index.jpg", video: Boolean = false) =
        MediaTile(MediaEntry(index.toString(), name, if (video) "video" else "photo", 4096, stamp(0),
            cover = rating, shape = shape))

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
        assertEquals(0, timeline.group(0).plan.frame(0) { photo(it) }.cover)
        assertEquals(1, timeline.group(2).plan.frame(0) { photo(it) }.cuts.size)
        assertEquals(0L, timeline.group(4).stamp)
        val dense = PhotoTimeline(5, 9, days, months = true, zone = utc)
        assertEquals(3, dense.rows)
        assertEquals(8, dense.start(2))
        assertEquals(stamp(0), dense.group(1).stamp)
    }

    @Test fun pinchAnchorsTheCellUnderTheFingersIncludingTheOpeningMosaic() {
        val grid = MosaicPlan(3, 8)
        val opening = grid.frame(0) { photo(it) }
        assertEquals(0, opening.itemAt(.2f, .8f))
        assertEquals(1, opening.itemAt(.9f, .25f))
        assertEquals(2, opening.itemAt(.9f, .75f))
        assertEquals(5, grid.frame(1) { photo(it) }.itemAt(.95f, .5f))
        assertEquals(7, grid.frame(2) { photo(it) }.itemAt(1f, 1f))
    }

    @Test fun strongestFrameWinsWithinEachPairAndEachDayWithoutChangingPagerOrder() {
        val items = List(15) { i -> when (i) {
            0 -> photo(i, 3, "tall", name = "Screenshot_123.png")
            1, 8, 12 -> photo(i, 2, "square")
            4 -> photo(i, 3, "wide")
            5 -> photo(i, 3, "wide", name = "VID_5.mp4", video = true)
            9, 14 -> photo(i, 3, "tall")
            else -> photo(i, 0, "tall")
        } }
        val timeline = PhotoTimeline(3, items.size, listOf(stamp(0) to 12, stamp(1) to 3), zone = utc)
        val winners = mutableListOf<Int>()
        val indices = mutableListOf<Int>()
        repeat(timeline.rows) { row ->
            val group = timeline.group(row)
            val frame = group.plan.frame(row - group.row) { items[group.first + it] }
            if (frame.cover >= 0) winners.add(group.first + frame.start + frame.cover)
            for (cut in frame.cuts) {
                val index = group.first + frame.itemAt(cut.x + cut.width / 2, cut.y + cut.height / 2)
                assertEquals(row, timeline.rowOf(index))
                indices.add(index)
            }
        }
        assertEquals(listOf(5, 9, 14), winners)
        assertEquals(items.indices.toList(), indices)
    }

    @Test fun shapeChangesTheCropAndScreensNeverBecomeCovers() {
        val grid = MosaicPlan(3, 3)
        fun frame(shape: String) = grid.frame(0) { photo(it, if (it == 1) 3 else 0, shape) }
        val tall = frame("tall")
        val wide = frame("wide")
        assertTrue(tall.cuts[1].width < tall.height)
        assertTrue(wide.cuts[1].width > wide.height)
        val square = frame("square")
        assertEquals(square.height, square.cuts[1].width, .001f)
        assertEquals(-1, grid.frame(0) { photo(it, 0, "tall") }.cover)
        assertEquals(-1, grid.frame(0) { photo(it, 1, "square") }.cover)
        assertEquals(-1, grid.frame(0) { photo(it, name = "Screen Shot $it.png") }.cover)
        assertEquals(-1, grid.frame(0) { if (it == 1) null else photo(it, 3, "wide") }.cover)
        assertEquals(-1, MosaicPlan(3, 1).frame(0) { photo(it, 0, "tall") }.cover)
    }

    @Test fun adaptiveRowsFillEveryPixelAndRoundTripAcrossZoomLevelsAndTailSizes() {
        for (columns in 2..7) for (count in 1..42) {
            val items = List(count) { photo(it, if (it % 3 == 1) 3 else 2, listOf("wide", "tall", "square")[it % 3]) }
            val plan = MosaicPlan(columns, count, mirror = count % 2 == 1)
            var expected = 0
            repeat(plan.rows) { row ->
                val frame = plan.frame(row, items::get)
                val width = 1087
                val height = mosaicHeight(width, 5, frame.height)
                var area = 0
                for (cut in frame.cuts) {
                    val left = cut.left(width)
                    val top = cut.top(height)
                    val right = cut.right(width)
                    val bottom = cut.bottom(height)
                    assertTrue(left in 0 until right && right <= width)
                    assertTrue(top in 0 until bottom && bottom <= height)
                    area += (right - left) * (bottom - top)
                    assertEquals(row, plan.rowOf(expected))
                    assertEquals(expected++, frame.itemAt((left + right) * .5f / width, (top + bottom) * .5f / height))
                }
                assertEquals(width * height, area)
            }
            assertEquals(count, expected)
        }
    }

    @Test fun aPinchRetainsThePositionInsideTheSelectedTileAndIgnoresTheDateHeading() {
        val items = listOf(photo(0, 0), photo(1, 3, "tall"), photo(2, 1))
        val before = MosaicPlan(3, 3, mirror = true).frame(0, items::get)
        val width = 1079
        val gap = 5
        val oldHeight = mosaicHeight(width, gap, before.height)
        val heading = 122
        val firstPixel = -320 + heading
        val y = firstPixel + oldHeight * .75f
        val index = before.itemAt(.1f, (y - firstPixel) / oldHeight)
        assertEquals(2, index)
        val fraction = before.cuts[index].relativeY(y - firstPixel, oldHeight, gap)
        val after = MosaicPlan(2, 3, varied = false).frame(1, items::get)
        val newHeight = mosaicHeight(width, gap, after.height)
        val cut = after.cuts[index - after.start]
        val offset = y - cut.pixelY(fraction, newHeight, gap)
        assertEquals(fraction, cut.relativeY(y - offset, newHeight, gap), .0001f)
        assertTrue(fraction in 0.49f..0.52f)
    }

    @Test fun aHeldTapFollowsItsIdInsideThePageOrCancelsIfItWasRemoved() {
        val page = listOf(photo(19), photo(20), photo(21))
        assertEquals(49, page.pressedIndex(49, "20", 48))
        val updated = listOf(photo(18)) + page
        assertEquals(50, updated.pressedIndex(49, "20", 48))
        assertNull(updated.pressedIndex(49, "17", 48))
        assertEquals(2, updated.pressedIndex(1, "20", 0))
    }

    @Test fun viewerReturnChecksTheChosenTileEvenWhenItsRowIsPartlyVisible() {
        val frame = MosaicPlan(3, 3).frame(0) { photo(it, if (it == 0) 3 else 0, "square") }
        val origin = -430
        assertTrue(frame.cuts[0].visible(origin, 800, 6, 0, 1600))
        assertFalse(frame.cuts[1].visible(origin, 800, 6, 0, 1600))
        assertTrue(frame.cuts[2].visible(origin, 800, 6, 0, 1600))
    }

    @Test fun manualGridNeverReordersOrExpandsAPartialRow() {
        val plan = MosaicPlan(3, 7, varied = false)
        assertEquals(3, plan.rows)
        repeat(plan.rows) { row ->
            val frame = plan.frame(row) { error("Uniform rows need no metadata") }
            assertEquals(-1, frame.cover)
            assertTrue(frame.cuts.all { it.width == 1f / 3 && it.height == 1f })
            assertEquals(1f / 3, frame.height, 0f)
        }
    }

    @Test fun storyCoversSelectTheBestActualMatchesWithoutMovingTheCollection() {
        val items = listOf(photo(0, 0), photo(1, 1), photo(2, 2), photo(3, 1), photo(4, 3), photo(5, 3, video = true))
        val story = PhotoStory(PhotoCollection("id", "Hills", "", "grid", listOf("hills")), items)
        val covers = story.covers()
        assertEquals(listOf("5", "2", "1", "4"), covers.map { it.item.id })
        assertEquals(5, story.tiles.indexOf(covers.first()))
        assertEquals(items.indices.map { it.toString() }, story.tiles.map { it.item.id })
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
