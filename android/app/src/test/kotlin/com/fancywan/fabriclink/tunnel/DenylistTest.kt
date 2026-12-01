package com.fancywan.fabriclink.tunnel

import org.junit.Assert.assertEquals
import org.junit.Test

/** Same cases as desktop/service/internal/profile/denylist_test.go. */
class DenylistTest {
    @Test fun lines() {
        val cases = mapOf(
            "client\ndev tun\nauth-user-pass\nverb 3\n" to listOf(),
            "script-security 1\nscript-security 3\n" to listOf(),
            "up /tmp/x.sh\n--down y\n" to listOf(1, 2),
            "<ca>\nup inside-pem-is-ignored\n</ca>\nca /etc/ca.pem\n" to listOf(4),
            "tls-auth 1\nauth-user-pass /etc/p.txt\nplugin a.so\n" to listOf(2, 3),
            "<connection>\nremote a 1194\nup /x\n</connection>\n" to listOf(3),
            "<CA>\nup x\n</CA>\r\nUP y\r\n" to listOf(4),
            "<tls-crypt>\nlog /x\n</tls-crypt>\nmanagement 127.0.0.1 7505\n" to listOf(4),
        )
        for ((input, want) in cases) assertEquals(input, want, Denylist.check(input).map { it.line })
    }

    @Test fun string() = assertEquals("line 1: up (runs a program)", Denylist.check("up /x\n")[0].toString())
}
