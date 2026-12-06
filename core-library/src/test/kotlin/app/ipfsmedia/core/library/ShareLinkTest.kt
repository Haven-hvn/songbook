package app.ipfsmedia.core.library
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
class ShareLinkTest {
    @Test fun `entity id round trips as url param`() {
        val url = ShareLink.urlFor("0xabc")
        assertEquals("0xabc", ShareLink.entityIdFrom(url))
    }
    @Test fun `blank id has no share link`() { assertNull(ShareLink.urlFor("")); assertNull(ShareLink.urlFor(null)) }
}
