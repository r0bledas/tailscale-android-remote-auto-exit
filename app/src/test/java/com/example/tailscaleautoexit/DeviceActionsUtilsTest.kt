package com.example.tailscaleautoexit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceActionsUtilsTest {

    @Test
    fun sanitizeFilenameStripsTraversalAndUnsafeCharacters() {
        assertEquals("passwd", DeviceActions.sanitizeFilename("../../etc/passwd"))
        assertEquals("secret.txt", DeviceActions.sanitizeFilename("C:\\Users\\test\\..\\secret.txt"))
        assertEquals("my_file_name_.pdf", DeviceActions.sanitizeFilename("my:file*name?.pdf"))
        assertEquals("hidden", DeviceActions.sanitizeFilename("...hidden"))
        assertEquals("dropped_file_12345.bin", DeviceActions.sanitizeFilename("   ..  ", 12345L))
        assertEquals("dropped_file_12345.bin", DeviceActions.sanitizeFilename(null, 12345L))

        val longName = "a".repeat(220) + ".tar.gz"
        val truncated = DeviceActions.sanitizeFilename(longName)
        assertTrue(truncated.length <= 180)
        assertTrue(truncated.endsWith(".gz"))
    }

    @Test
    fun validateHttpUrlAllowsHttpAndHttpsOnly() {
        assertEquals("https://example.com/path?a=1", DeviceActions.validateHttpUrl("  https://example.com/path?a=1  "))
        assertEquals("http://100.64.1.2:8080/status", DeviceActions.validateHttpUrl("http://100.64.1.2:8080/status"))

        assertNull(DeviceActions.validateHttpUrl(""))
        assertNull(DeviceActions.validateHttpUrl("   "))
        assertNull(DeviceActions.validateHttpUrl("javascript:alert(1)"))
        assertNull(DeviceActions.validateHttpUrl("file:///etc/passwd"))
        assertNull(DeviceActions.validateHttpUrl("intent://scan/#Intent;end"))
        assertNull(DeviceActions.validateHttpUrl("https:///missing-host"))
    }
}
