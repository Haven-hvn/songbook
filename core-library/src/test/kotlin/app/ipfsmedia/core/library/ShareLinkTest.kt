package app.ipfsmedia.core.library
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
class ShareLinkTest {
    @Test fun `entity id round trips as url param`() {
        val url = ShareLink.urlFor("0xabc")
        assertEquals("0xabc", ShareLink.entityIdFrom(url))
    }
    @Test fun `blank id has no share link`() { assertNull(ShareLink.urlFor("")); assertNull(ShareLink.urlFor(null)) }
}
