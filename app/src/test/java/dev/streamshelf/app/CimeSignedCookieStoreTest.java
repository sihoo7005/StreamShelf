package dev.streamshelf.app;

import org.junit.Test;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class CimeSignedCookieStoreTest {
    private static final URI SIGNER = URI.create("https://ci.me/api/app/streams/sign-cookie");
    private static final URI MEDIA = URI.create("https://streaming.cf.ci.me/ivs/video/master.m3u8");

    @Test public void validCookiesAreSentUnquotedOnlyToTheCorrectPathAndDomain() throws Exception {
        CookieManager jar = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        List<String> headers = List.of(
            "CloudFront-Policy=test; Domain=.ci.me; Path=/ivs; Secure; HttpOnly",
            "CloudFront-Signature=test; Domain=.ci.me; Path=/ivs; Secure; HttpOnly",
            "CloudFront-Key-Pair-Id=test; Domain=.ci.me; Path=/ivs; Secure; HttpOnly"
        );
        assertEquals(3, CimeSignedCookieStore.install(jar, SIGNER, MEDIA, headers));
        String cookie = String.join("; ", jar.get(MEDIA, Map.of()).getOrDefault("Cookie", List.of()));
        assertTrue(cookie.contains("CloudFront-Policy=test"));
        assertTrue(cookie.contains("CloudFront-Signature=test"));
        assertTrue(cookie.contains("CloudFront-Key-Pair-Id=test"));
        assertFalse(cookie.contains("$Version"));
        assertTrue(jar.get(URI.create("https://unrelated.example/ivs/video"), Map.of())
            .getOrDefault("Cookie", List.of()).isEmpty());
        assertTrue(jar.get(URI.create("https://streaming.cf.ci.me/other"), Map.of())
            .getOrDefault("Cookie", List.of()).isEmpty());
    }

    @Test public void invalidCookiesAndUntrustedIssuersAreRejected() {
        CookieManager jar = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        List<String> headers = List.of(
            "CloudFront-Policy=test; Domain=.other.example; Path=/ivs; Secure",
            "CloudFront-Signature=test; Domain=.ci.me; Path=/ivs",
            "CloudFront-Key-Pair-Id=test; Domain=.ci.me; Path=/other; Secure",
            "Other=test; Domain=.ci.me; Path=/ivs; Secure",
            "CloudFront-Policy=test; Domain=.ci.me; Path=/ivs; Secure; Max-Age=0"
        );
        assertEquals(0, CimeSignedCookieStore.install(jar, SIGNER, MEDIA, headers));
        assertTrue(jar.getCookieStore().getCookies().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> CimeSignedCookieStore.install(
            jar, URI.create("https://other.example/api/app/streams/sign-cookie"), MEDIA, headers));
        assertThrows(IllegalArgumentException.class, () -> CimeSignedCookieStore.install(
            jar, SIGNER, URI.create("https://other.example/ivs/video"), headers));
    }
}
