package dev.dheeraj.pocket.download.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    @Test
    fun findsTheLinkInsideSharedText() {
        assertEquals("https://example.com/watch?v=a_b-", Links.find("Look at this https://example.com/watch?v=a_b- , it's great"))
        assertEquals("https://example.com/a", Links.find("(https://example.com/a)."))
        assertEquals("https://example.com/a_(b)", Links.find("see https://example.com/a_(b)"))
        assertEquals("https://example.com/clip", Links.find("HTTPS://Example.com/clip"))
        assertEquals("https://youtu.be/abc", Links.find("  youtu.be/abc\n"))
    }

    @Test
    fun ignoresTextThatIsNotALink() {
        for (text in listOf("", "hello", "notes.txt", "v1.2.3", "me@example.com", "file:///sdcard/a.mp4", "ftp://example.com/a.mp4", "javascript:alert(1)")) {
            assertNull(text, Links.find(text))
        }
    }

    @Test
    fun acceptsAPlainDomainOnlyWhenSubmitted() = runBlocking {
        assertNull(Links.find("example.com"))
        assertEquals("https://example.com/", Links.require("example.com"))
        for (text in listOf("", "hello there", "https://", "http://nodots/", "https://exa mple.com", "https://example.com:99999/")) {
            assertFails(EngineError.INVALID_LINK) { Links.require(text) }
        }
    }

    @Test
    fun refusesLinksWithCredentials() = runBlocking {
        assertFails(EngineError.INVALID_LINK) { Links.require("https://user:secret@example.com/a.mp4") }
    }

    @Test
    fun escapesWithoutBreakingExistingEscapes() {
        assertEquals("https://example.com/a%20b%C3%A9.mp4?q=100%25", Links.normalize("https://example.com/a%20bé.mp4?q=100%"))
        assertEquals("https://xn--bcher-kva.example/", Links.normalize("https://bücher.example"))
        assertEquals("https://example.com/%F0%9F%8E%AC", Links.normalize("https://example.com/🎬"))
    }

    @Test
    fun joinsRelativeLinks() {
        val base = "https://example.com/a/b/page?x=1"
        assertEquals("https://example.com/a/b/c.mp4", Links.resolve(base, "c.mp4"))
        assertEquals("https://example.com/c.mp4", Links.resolve(base, "/c.mp4#t=10"))
        assertEquals("https://cdn.example.com/c.mp4", Links.resolve(base, "//cdn.example.com/c.mp4"))
        assertEquals("https://example.com/a/b/page?y=2", Links.resolve(base, "?y=2"))
        for (link in listOf("blob:https://example.com/1", "data:video/mp4;base64,AAAA", "javascript:void(0)", "#top", "")) {
            assertNull(link, Links.resolve(base, link))
        }
    }

    @Test
    fun sendsTheFullPageOnlyToItsOwnSite() {
        assertEquals("https://a.example/page?id=1", Links.refererFor("https://a.example/page?id=1#x", "https://a.example/v.mp4"))
        assertEquals("https://a.example/", Links.refererFor("https://a.example/page?id=1", "https://b.example/v.mp4"))
        assertNull(Links.refererFor("https://a.example/page", "http://b.example/v.mp4"))
    }

    @Test
    fun namesFilesFromTheirLink() {
        assertEquals("My clip", Links.name("https://example.com/My_clip.mp4?token=1"))
        assertEquals("a b+c", Links.name("https://example.com/a%20b+c.webm"))
        assertNull(Links.name("https://example.com/hls/master.m3u8"))
        assertNull(Links.name("https://example.com/"))
    }
}
