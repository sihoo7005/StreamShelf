package dev.streamshelf.app;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Accept only CI.ME's public signing cookies for its own streaming CDN.
 * Keep the server-provided domain, path, Secure and expiry restrictions.
 * Never expose cookie values in diagnostic output.
 */
public final class CimeSignedCookieStore {
    private static final String PUBLIC_SIGN_PATH = "/api/app/streams/sign-cookie";

    private CimeSignedCookieStore() { }

    public static final class InstallResult {
        public int parsed, installed, fromParentDomain, malformedHeaders;
        public int rejectedName, rejectedInsecure, rejectedExpired;
        public int rejectedDomain, rejectedHost, rejectedPath;

        public String safeSummary() {
            return "파싱=" + parsed +
                " · 상위 ci.me 도메인 허용=" + fromParentDomain +
                " · 거부: 이름=" + rejectedName +
                ", Secure=" + rejectedInsecure +
                ", 만료=" + rejectedExpired +
                ", 도메인=" + rejectedDomain +
                ", 대상 호스트=" + rejectedHost +
                ", 경로=" + rejectedPath +
                ", 파싱 실패=" + malformedHeaders;
        }
    }

    public static int install(CookieManager jar, URI issuer, URI media,
                              List<String> setCookieHeaders) {
        return installDetailed(jar, issuer, media, setCookieHeaders).installed;
    }

    public static InstallResult installDetailed(CookieManager jar, URI issuer,
                                               URI media, List<String> setCookieHeaders) {
        if (jar == null || issuer == null || media == null || setCookieHeaders == null ||
            !"https".equalsIgnoreCase(issuer.getScheme()) ||
            !"ci.me".equalsIgnoreCase(issuer.getHost()) ||
            !PUBLIC_SIGN_PATH.equals(issuer.getPath()) ||
            issuer.getPort() != -1 || issuer.getUserInfo() != null ||
            !"https".equalsIgnoreCase(media.getScheme()) ||
            !"streaming.cf.ci.me".equalsIgnoreCase(media.getHost()) ||
            (media.getPort() != -1 && media.getPort() != 443) ||
            media.getUserInfo() != null) {
            throw new IllegalArgumentException("Expected CI.ME public signer and streaming CDN");
        }

        InstallResult result = new InstallResult();
        for (String header : setCookieHeaders) {
            if (header == null) {
                result.malformedHeaders++;
                continue;
            }
            List<HttpCookie> cookies;
            try { cookies = HttpCookie.parse(header); }
            catch (IllegalArgumentException ignored) {
                result.malformedHeaders++;
                continue;
            }
            for (HttpCookie cookie : cookies) {
                result.parsed++;
                String name = cookie.getName();
                if (!"CloudFront-Policy".equalsIgnoreCase(name) &&
                    !"CloudFront-Expires".equalsIgnoreCase(name) &&
                    !"CloudFront-Signature".equalsIgnoreCase(name) &&
                    !"CloudFront-Key-Pair-Id".equalsIgnoreCase(name)) {
                    result.rejectedName++;
                    continue;
                }
                if (!cookie.getSecure()) {
                    result.rejectedInsecure++;
                    continue;
                }
                if (cookie.hasExpired()) {
                    result.rejectedExpired++;
                    continue;
                }

                String domain = cookie.getDomain();
                if (domain == null) {
                    result.rejectedDomain++;
                    continue;
                }
                domain = domain.toLowerCase(Locale.ROOT);
                if (domain.startsWith(".")) domain = domain.substring(1);
                // A signed cookie from ci.me may legitimately cover all ci.me
                // subdomains, including streaming.cf.ci.me.
                if (!"ci.me".equals(domain) && !"cf.ci.me".equals(domain) &&
                    !"streaming.cf.ci.me".equals(domain)) {
                    result.rejectedDomain++;
                    continue;
                }
                String mediaHost = media.getHost().toLowerCase(Locale.ROOT);
                if (!mediaHost.equals(domain) && !mediaHost.endsWith("." + domain)) {
                    result.rejectedHost++;
                    continue;
                }

                String path = cookie.getPath(), mediaPath = media.getPath();
                if (path == null || path.isEmpty() || !path.startsWith("/") ||
                    mediaPath == null || !mediaPath.startsWith(path) ||
                    (!path.endsWith("/") && path.length() != mediaPath.length() &&
                     mediaPath.charAt(path.length()) != '/')) {
                    result.rejectedPath++;
                    continue;
                }
                // CloudFront expects the unquoted browser-style Cookie header.
                cookie.setVersion(0);
                jar.getCookieStore().add(media, cookie);
                result.installed++;
                if ("ci.me".equals(domain)) result.fromParentDomain++;
            }
        }
        return result;
    }
}
