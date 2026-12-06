package app.ipfsmedia.core.library
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
class ShareLinkTest {
    @Test fun `entity id round trips as url param`() {
        val url = ShareLink.urlFor("0xabc")
        assertEquals("0xabc", ShareLink.entityIdFrom(url))
    }
    @Test fun `blank id has no share link`() { assertNull(ShareLink.urlFor("")); assertNull(ShareLink.urlFor(null)) }
}
