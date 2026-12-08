package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.web.WebUrls
import org.junit.Assert.assertEquals
import org.junit.Test

class WebUrlsTest {
    @Test fun urlsStay() {
        assertEquals("https://example.com/a?b=1", WebUrls.resolve("https://example.com/a?b=1"))
        assertEquals("http://x.org", WebUrls.resolve("  http://x.org "))
        assertEquals("about:blank", WebUrls.resolve("about:blank"))
    }

    @Test fun hostsGetHttps() {
        assertEquals("https://wikipedia.org", WebUrls.resolve("wikipedia.org"))
        assertEquals("https://news.ycombinator.com/item?id=1", WebUrls.resolve("news.ycombinator.com/item?id=1"))
        assertEquals("http://localhost:8080", WebUrls.resolve("localhost:8080"))
        assertEquals("http://192.168.1.10/admin", WebUrls.resolve("192.168.1.10/admin"))
    }

    @Test fun wordsAreSearched() {
        assertEquals(WebUrls.SEARCH + "ubuntu+desk", WebUrls.resolve("ubuntu desk"))
        assertEquals(WebUrls.SEARCH + "weather", WebUrls.resolve("weather"))
        assertEquals(WebUrls.SEARCH + "what+is+1.5+inches", WebUrls.resolve("what is 1.5 inches"))
        assertEquals(WebUrls.START, WebUrls.resolve("   "))
    }

    @Test fun display() {
        assertEquals("wikipedia.org", WebUrls.display("https://www.wikipedia.org/wiki/Main_Page"))
        assertEquals("ubuntu desk", WebUrls.display(WebUrls.SEARCH + "ubuntu+desk"))
        assertEquals("", WebUrls.display(WebUrls.START))
        assertEquals("", WebUrls.editable(WebUrls.START))
    }
}
