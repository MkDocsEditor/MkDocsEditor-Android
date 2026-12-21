package de.markusressel.mkdocsrestclient.sync.websocket

import kotlin.test.Test
import kotlin.test.assertEquals

/** OkHttp counts the queue in UTF-8 bytes, so the size of a message is counted the same way */
class WebsocketMessageSizeTest {

    @Test
    fun `sizes are counted in UTF-8`() {
        assertEquals(5, WebsocketConnectionHandler.utf8Size("hello"))
        assertEquals(2, WebsocketConnectionHandler.utf8Size("ä"))
        assertEquals(3, WebsocketConnectionHandler.utf8Size("€"))
        assertEquals(4, WebsocketConnectionHandler.utf8Size("🎉"))
    }
}
