package ca.allyscan.audit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class ScanAddressTest {

    @ParameterizedTest
    @CsvSource({
            "example.com,               https://example.com",
            "'  example.com/a?b=c ',    https://example.com/a?b=c",
            "example.com:8443,          https://example.com:8443",
            "http://example.com,        http://example.com",
            "HTTPS://example.com,       HTTPS://example.com",
            "ftp://example.com,         ftp://example.com",
    })
    void addsHttpsOnlyWhenItIsMissing(String typed, String expected) {
        assertEquals(expected, ScanService.withScheme(typed));
    }

    @ParameterizedTest
    @CsvSource({"localhost:8080", "127.0.0.1", "javascript:alert(1)", "ftp://example.com", "''"})
    void aShortAddressIsStillChecked(String typed) {
        assertThrows(UrlGuard.BlockedUrlException.class,
                () -> UrlGuard.requirePublicHttpUrl(ScanService.withScheme(typed)));
    }
}
