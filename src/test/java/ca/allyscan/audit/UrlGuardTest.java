package ca.allyscan.audit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** IP literals only, so these never depend on DNS or a network connection. */
class UrlGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1/",                 // loopback
            "http://localhost:8080/",            // loopback by name
            "http://0.0.0.0/",                   // "any" address
            "http://10.1.2.3/",                  // private
            "http://172.16.0.1/",                // private
            "http://192.168.1.1/",               // private (home routers)
            "http://169.254.169.254/latest/",    // cloud metadata service
            "http://100.64.0.1/",                // carrier-grade NAT
            "http://[::1]/",                     // IPv6 loopback
            "http://[fdaa::3]/",                 // Fly's private network (unique-local)
            "http://[fe80::1]/",                 // IPv6 link-local
            "http://[::ffff:127.0.0.1]/",        // IPv4 loopback written as IPv6
            "http://[64:ff9b::a9fe:a9fe]/",      // 169.254.169.254 via NAT64
    })
    void blocksPrivateAndInternalAddresses(String url) {
        assertThrows(UrlGuard.BlockedUrlException.class, () -> UrlGuard.requirePublicHttpUrl(url));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "ftp://8.8.8.8/",
            "javascript:alert(1)",
            "not a url",
            "http:///no-host",
            "",
    })
    void blocksNonHttpOrMalformedUrls(String url) {
        assertThrows(UrlGuard.BlockedUrlException.class, () -> UrlGuard.requirePublicHttpUrl(url));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://8.8.8.8/",
            "http://1.1.1.1:8080/path?q=1",
            "https://[2606:4700:4700::1111]/",
            "  https://8.8.8.8/  ",              // stray whitespace from a paste
    })
    void allowsPublicAddresses(String url) {
        assertDoesNotThrow(() -> UrlGuard.requirePublicHttpUrl(url));
    }
}
