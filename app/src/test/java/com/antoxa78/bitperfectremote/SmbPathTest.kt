package com.antoxa78.bitperfectremote

import com.antoxa78.bitperfectremote.ui.smbHost
import com.antoxa78.bitperfectremote.ui.smbLabel
import com.antoxa78.bitperfectremote.ui.withoutUriCredentials
import org.junit.Assert.assertEquals
import org.junit.Test

class SmbPathTest {
    @Test fun `credentials are removed only from authority`() {
        assertEquals("smb://host/share@name", withoutUriCredentials("smb://host/share@name"))
        assertEquals("smb://host/share@name", withoutUriCredentials("smb://user:pass@host/share@name"))
        assertEquals("smb://host/share@name", withoutUriCredentials("smb://user@host/share@name"))
    }

    @Test fun `at in share does not corrupt label or host`() {
        assertEquals("share@name", smbLabel("smb://host/share@name"))
        assertEquals("host", smbHost("smb://host/share@name"))
        assertEquals("share@name", smbLabel("smb://user:pass@host/share@name"))
        assertEquals("host", smbHost("smb://user:pass@host/share@name"))
    }

    @Test fun `optional port IPv6 query fragment and Unicode are handled`() {
        assertEquals("host", smbHost("smb://user:pass@host:445/share"))
        assertEquals("::1", smbHost("smb://[::1]:445/share"))
        assertEquals("smb://host/share?x=@y#@z", withoutUriCredentials("smb://user@host/share?x=@y#@z"))
        assertEquals("share@name", smbLabel("smb://user@host/share@name"))
    }
}
