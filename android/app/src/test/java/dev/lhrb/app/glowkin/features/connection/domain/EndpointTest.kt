package dev.lhrb.app.glowkin.features.connection.domain

import org.junit.Assert.*
import org.junit.Test

class EndpointTest {
    @Test fun `accepts DNS WLAN Tailscale IPv4 and IPv6 with boundary ports`() {
        for (host in listOf("pc", "pc.home", "pc.tail123.ts.net", "192.168.1.10", "100.101.102.103", "::1", "fd7a:115c:a1e0::1234", "[::1]")) {
            for (port in listOf(1, 65535)) {
                val endpoint = Endpoint.parse(host, port)
                assertEquals("host=$host", host.removePrefix("[").removeSuffix("]"), endpoint.host)
                assertEquals(port, endpoint.port)
            }
        }
    }

    @Test fun `rejects URLs malformed addresses and invalid ports`() {
        for (host in listOf("", " ", "http://pc", "pc/path", "pc?x=1", "user@pc", "pc:8787", "999.1.1.1", "192.168.1", "bad host", "-pc.home", "pc..home", "[::1", "::gg", "[pc]")) {
            assertThrows(host, InvalidEndpoint::class.java) { Endpoint.parse(host, 8787) }
        }
        for (port in listOf(-1, 0, 65536)) {
            assertThrows(InvalidEndpoint::class.java) { Endpoint.parse("pc", port) }
        }
    }
}
