package com.fancywan.fabriclink.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ValidateTest {
    private val node = Node("n1", "Node 1")
    private fun req(profile: String = "client\nremote example.invalid 1194\n", user: String = "u", pass: String = "secret-pw") =
        ConnectRequest(profile, user, pass, node)

    @Test fun valid() = assertNull(validate(req()))

    @Test fun profileRejectedNamesTheDirective() {
        val e = validate(req(profile = "client\nup /bin/sh\n"))!!
        assertEquals("profile_rejected", e.code)
        assertEquals("profile contains a forbidden directive: line 2: up (runs a program)", e.message)
    }

    @Test fun emptyProfile() = assertEquals("invalid_request", validate(req(profile = " \n"))?.code)

    @Test fun badCredentials() {
        assertEquals("invalid_request", validate(req(user = ""))?.code)
        assertEquals("invalid_request", validate(req(user = "a\nb"))?.code)
        assertEquals("invalid_request", validate(req(pass = "p\r"))?.code)
        assertEquals("invalid_request", validate(req(pass = "p\u0000"))?.code)
        assertNull(validate(req(pass = "")))
    }

    @Test fun toStringHidesPassword() = assertFalse(req().toString().contains("secret-pw"))
}
