package dev.dheeraj.pocket.download.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlTest {
    private fun scan(html: String) = Html(html, "https://site.example/watch/page").scan()

    private fun PageScan.links() = items.map { item -> item.sources.map { it.url } }

    @Test
    fun listsEveryPlayerWithItsSources() {
        val scan = scan(
            """
            <html><head><title>Two &amp; more</title></head><body>
            <!-- <video src="/commented.mp4"></video> -->
            <video title="First" poster="/p.jpg"><source src="a_1080p.mp4" type="video/mp4"><source src='a.webm' type='video/webm' label="480p"></video>
            <picture><source srcset="/x.webp" src="/not-video.webp"></picture>
            <video data-src="/stream?id=7&amp;q=1" aria-label=Second></video>
            <audio controls src="/talk.mp3"></audio>
            </body></html>
            """,
        )
        assertEquals("Two & more", scan.title)
        assertEquals(
            listOf(
                listOf("https://site.example/watch/a_1080p.mp4", "https://site.example/watch/a.webm"),
                listOf("https://site.example/stream?id=7&q=1"),
                listOf("https://site.example/talk.mp3"),
            ),
            scan.links(),
        )
        assertEquals(listOf("First", "Second", null), scan.items.map { it.title })
        assertEquals("https://site.example/p.jpg", scan.items[0].thumbnail)
        assertEquals(listOf(1080, 480), scan.items[0].sources.map { it.height })
    }

    @Test
    fun listsTheSameVideoOnce() {
        val scan = scan(
            """
            <meta property="og:title" content="A film">
            <meta property="og:image" content="/cover.jpg">
            <meta property="og:video:url" content="https://site.example/film.mp4">
            <meta property="og:video:type" content="video/mp4">
            <script type="application/ld+json">{"@context":"https://schema.org","@graph":[{"@type":["VideoObject"],"name":"A film",
              "contentUrl":"https:\/\/site.example\/film.mp4","thumbnailUrl":["/t.jpg"],"duration":"PT1H2M3S"}]}</script>
            <video src="/film.mp4"></video>
            """,
        )
        assertEquals(listOf(listOf("https://site.example/film.mp4")), scan.links())
        assertEquals("A film", scan.items[0].title)
        assertEquals("https://site.example/cover.jpg", scan.items[0].thumbnail)
        assertEquals(3723.0, scan.items[0].seconds!!, 0.0)
    }

    @Test
    fun namesLinksByTheirTextUnlessItSaysNothing() {
        val scan = scan("""<a href="/one.mp4"><b>Opening</b> night</a> <a href="/two.webm">Download</a> <a href="/about">About</a>""")
        assertEquals(listOf("Opening night", null), scan.items.map { it.title })
    }

    @Test
    fun readsPlayersSetUpInScriptsOnlyWhenNothingIsDeclared() {
        val script = """<script>player({"file":"https:\/\/cdn.example\/v\/master.m3u8?a=1\u0026b=2"})</script>"""
        assertEquals(listOf(listOf("https://cdn.example/v/master.m3u8?a=1&b=2")), scan(script).links())
        assertEquals(listOf(listOf("https://site.example/x.mp4")), scan("$script<video src=/x.mp4></video>").links())
    }

    @Test
    fun treatsEmbeddedPagesAsFramesNotMedia() {
        val scan = scan("""<meta property="og:video" content="https://site.example/embed/1"><meta property="og:video:type" content="text/html"><iframe src="//player.example/9"></iframe>""")
        assertTrue(scan.items.isEmpty())
        assertEquals(listOf("https://player.example/9"), scan.frames)
    }

    @Test
    fun survivesBrokenMarkup() {
        for (html in listOf("", "<", "<video", "<video src", "<video src=\"", "<a href='x.mp4'", "<script>", "<!--", "</", "<title>x", "a < b > c", "<video src=x.mp4/>")) scan(html)
        assertNull(scan("<script type=\"application/ld+json\">{broken</script>").title)
    }

    @Test
    fun decodesEntitiesWithoutTouchingLinkParameters() {
        assertEquals("a&b", Html.decode("a&amp;b"))
        assertEquals("it\u2019s \uD83C\uDFAC", Html.decode("it&rsquo;s &#x1F3AC;"))
        assertEquals("?x=1&copy=2&lt=3", Html.decode("?x=1&copy=2&lt=3"))
    }
}
