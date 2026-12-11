package com.antoxa78.bitperfectremote

import com.antoxa78.bitperfectremote.data.MpdCommandException
import com.antoxa78.bitperfectremote.data.mpdQuote
import com.antoxa78.bitperfectremote.data.redactSensitiveMpdText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MpdProtocolTest {
    @Test fun `quotes spaces quotes backslashes tabs unicode and SMB URIs`() {
        assertEquals("\"plain\"", mpdQuote("plain"))
        assertEquals("\"two words\"", mpdQuote("two words"))
        assertEquals("\"a\\\"b\"", mpdQuote("a\"b"))
        assertEquals("\"a\\\\b\"", mpdQuote("a\\b"))
        assertEquals("\"a\tb\"", mpdQuote("a\tb"))
        assertEquals("\"音乐\"", mpdQuote("音乐"))
        assertEquals("\"smb://user:pass@host/share/name\"", mpdQuote("smb://user:pass@host/share/name"))
    }

    @Test fun `rejects protocol line injection`() {
        assertThrows(IllegalArgumentException::class.java) { mpdQuote("x\nclear") }
        assertThrows(IllegalArgumentException::class.java) { mpdQuote("x\r\nclear") }
    }

    @Test fun `ACK parsing keeps code command reason and redacts URI credentials`() {
        val e = MpdCommandException.parse(
            "ACK [50@0] {add} smb://user:secret@host/share No such directory"
        )
        assertEquals(50, e.errorCode)
        assertEquals("add", e.command)
        assertEquals("smb://<credentials>@host/share No such directory", e.reason)
        assertEquals(e.reason, e.message)
        assertEquals("smb://<credentials>@host/share", redactSensitiveMpdText("smb://user:secret@host/share"))
    }
}
