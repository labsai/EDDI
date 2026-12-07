/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CrawlUrls} — page identity.
 *
 * <p>
 * Identity decides both what the crawler considers already visited and which
 * knowledge-base document a page updates, so errors here are invisible in
 * either direction: too little normalization ingests one page repeatedly, too
 * much silently skips pages that were never crawled.
 */
class CrawlUrlsTest {

    @Nested
    @DisplayName("canonicalize")
    class Canonicalize {

        @Test
        @DisplayName("preserves path case — the bug that silently skipped pages")
        void preservesPathCase() {
            // The draft lowercased the entire URL, so these two collapsed into one
            // entry and whichever was seen second was never crawled. Paths are
            // case-sensitive; hosts are not.
            assertNotEquals(CrawlUrls.canonicalize("https://example.com/Docs/Guide"),
                    CrawlUrls.canonicalize("https://example.com/docs/guide"));
            assertTrue(CrawlUrls.canonicalize("https://example.com/Docs/Guide").contains("/Docs/Guide"));
        }

        @Test
        @DisplayName("lowercases scheme and host")
        void lowercasesSchemeAndHost() {
            assertEquals("https://example.com/Path",
                    CrawlUrls.canonicalize("HTTPS://Example.COM/Path"));
        }

        @Test
        @DisplayName("drops the fragment — it is never sent to a server")
        void dropsFragment() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/docs"),
                    CrawlUrls.canonicalize("https://example.com/docs#installation"));
        }

        @Test
        @DisplayName("drops a default port but keeps a non-default one")
        void handlesPorts() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/a"),
                    CrawlUrls.canonicalize("https://example.com:443/a"));
            assertEquals(CrawlUrls.canonicalize("http://example.com/a"),
                    CrawlUrls.canonicalize("http://example.com:80/a"));
            assertTrue(CrawlUrls.canonicalize("https://example.com:8443/a").contains(":8443"));
        }

        @Test
        @DisplayName("folds a trailing slash")
        void foldsTrailingSlash() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/docs"),
                    CrawlUrls.canonicalize("https://example.com/docs/"));
        }

        @Test
        @DisplayName("folds an index filename into its directory")
        void foldsIndexFile() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/docs/"),
                    CrawlUrls.canonicalize("https://example.com/docs/index.html"));
        }

        @Test
        @DisplayName("strips tracking parameters so a campaign link is not a second document")
        void stripsTrackingParameters() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/post"),
                    CrawlUrls.canonicalize("https://example.com/post?utm_source=twitter&utm_campaign=launch"));
            assertEquals(CrawlUrls.canonicalize("https://example.com/post"),
                    CrawlUrls.canonicalize("https://example.com/post?gclid=abc123"));
        }

        @Test
        @DisplayName("keeps meaningful query parameters")
        void keepsMeaningfulParameters() {
            assertTrue(CrawlUrls.canonicalize("https://example.com/search?q=rag").contains("q=rag"));
        }

        @Test
        @DisplayName("sorts query parameters so link order does not create duplicates")
        void sortsQueryParameters() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/p?a=1&b=2"),
                    CrawlUrls.canonicalize("https://example.com/p?b=2&a=1"));
        }

        @Test
        @DisplayName("resolves dot segments")
        void resolvesDotSegments() {
            assertEquals(CrawlUrls.canonicalize("https://example.com/docs/guide"),
                    CrawlUrls.canonicalize("https://example.com/docs/./sub/../guide"));
        }

        @Test
        @DisplayName("returns something comparable for input it cannot parse")
        void handlesUnparseableInput() {
            assertEquals("", CrawlUrls.canonicalize(null));
            assertEquals("", CrawlUrls.canonicalize("   "));
            String odd = CrawlUrls.canonicalize("not a url at all");
            assertEquals(odd, CrawlUrls.canonicalize("not a url at all"), "must at least be stable");
        }
    }

    @Nested
    @DisplayName("scope helpers")
    class ScopeHelpers {

        @Test
        @DisplayName("same host matches")
        void sameHostMatches() {
            assertTrue(CrawlUrls.isSameSite("example.com", "example.com", false));
        }

        @Test
        @DisplayName("www is treated as the same site, which is what operators mean")
        void wwwIsSameSite() {
            assertTrue(CrawlUrls.isSameSite("www.example.com", "example.com", false));
            assertTrue(CrawlUrls.isSameSite("example.com", "www.example.com", false));
        }

        @Test
        @DisplayName("a subdomain is a different site unless subdomains are enabled")
        void subdomainsAreOptIn() {
            assertFalse(CrawlUrls.isSameSite("docs.example.com", "example.com", false));
            assertTrue(CrawlUrls.isSameSite("docs.example.com", "example.com", true));
        }

        @Test
        @DisplayName("an unrelated host never matches, even with subdomains enabled")
        void unrelatedHostNeverMatches() {
            assertFalse(CrawlUrls.isSameSite("evil.com", "example.com", true));
            assertFalse(CrawlUrls.isSameSite("notexample.com", "example.com", true));
            assertFalse(CrawlUrls.isSameSite(null, "example.com", true));
        }

        @Test
        @DisplayName("path prefixes normalize to leading and trailing slashes")
        void normalizesPathPrefix() {
            assertEquals("/docs/", CrawlUrls.normalizePathPrefix("docs"));
            assertEquals("/docs/", CrawlUrls.normalizePathPrefix("/docs"));
            assertEquals("/docs/", CrawlUrls.normalizePathPrefix("/docs/"));
            assertEquals("/", CrawlUrls.normalizePathPrefix(null));
            assertEquals("/", CrawlUrls.normalizePathPrefix(""));
        }

        @Test
        @DisplayName("a prefix includes the section's own landing page")
        void prefixIncludesItsOwnLandingPage() {
            // Scoping a crawl to /docs/ and then excluding /docs itself would drop the
            // section index, which is usually the most useful page in it.
            assertTrue(CrawlUrls.isUnderPathPrefix("/docs", "/docs/"));
            assertTrue(CrawlUrls.isUnderPathPrefix("/docs/guide", "/docs/"));
            assertFalse(CrawlUrls.isUnderPathPrefix("/blog/post", "/docs/"));
        }

        @Test
        @DisplayName("the root prefix admits everything")
        void rootPrefixAdmitsEverything() {
            assertTrue(CrawlUrls.isUnderPathPrefix("/anything/at/all", "/"));
        }

        @Test
        @DisplayName("only http and https are crawlable")
        void onlyHttpSchemes() {
            assertTrue(CrawlUrls.isHttpScheme("http://example.com"));
            assertTrue(CrawlUrls.isHttpScheme("https://example.com"));
            assertFalse(CrawlUrls.isHttpScheme("file:///etc/passwd"));
            assertFalse(CrawlUrls.isHttpScheme("javascript:alert(1)"));
            assertFalse(CrawlUrls.isHttpScheme("mailto:a@b.com"));
            assertFalse(CrawlUrls.isHttpScheme("ftp://example.com"));
        }

        @Test
        @DisplayName("path defaults to / when a URL has none")
        void pathDefaults() {
            assertEquals("/", CrawlUrls.path("https://example.com"));
            assertEquals("/docs/guide", CrawlUrls.path("https://example.com/docs/guide"));
            assertEquals("/", CrawlUrls.path("nonsense"));
        }

        @Test
        @DisplayName("encoded dot segments are resolved as the server resolves them")
        void encodedDotSegmentsResolved() {
            assertEquals("/users/evil", CrawlUrls.path("https://example.com/docs/%2e%2e/users/evil"));
            assertEquals("/users/evil", CrawlUrls.path("https://example.com/docs/%2E./users/evil"));
            // "..;" is a dot segment to Tomcat (parameters dropped), an ordinary segment to
            // nginx
            assertEquals("/users/evil", CrawlUrls.pathWithoutParameters("https://example.com/docs/..;/users/evil"));
            assertEquals("/docs/..;/users/evil", CrawlUrls.path("https://example.com/docs/..;/users/evil"));
            assertEquals("/private/..;/docs/a", CrawlUrls.path("https://example.com/private/..;/docs/a"));
            assertEquals("/docs/a", CrawlUrls.pathWithoutParameters("https://example.com/private/..;/docs/a"));
            // a segment that is only a parameter is empty once the parameter is dropped
            assertEquals("/private", CrawlUrls.pathWithoutParameters("https://example.com/docs/;x=1/../private"));
            // an ambiguous path keeps its raw form through canonicalization and stays out
            // of scope
            String ambiguous = CrawlUrls.canonicalize("https://example.com/docs/a%2f../../safe");
            assertNull(CrawlUrls.path(ambiguous), ambiguous);
            assertEquals("/docs/a", CrawlUrls.path("https://example.com/docs/%2e/a"));
            // an empty segment does not absorb the "..": the server merges the slashes
            assertEquals("/private/x", CrawlUrls.path("https://example.com/docs//%2e%2e/private/x"));
            assertEquals("/private/x", CrawlUrls.pathAndQuery("https://example.com/docs//%2e%2e/private/x"));
            assertEquals("/docs/a/", CrawlUrls.path("https://example.com/docs//a/"));
            // an encoded dot before a literal "..": the server decodes the dot first
            assertEquals("/private", CrawlUrls.path("https://example.com/docs/%2e/../private"));
            assertEquals("https://example.com/private", CrawlUrls.canonicalize("https://example.com/docs/%2e/../private"),
                    "the identity is the served path too, not URI.normalize()'s /docs/private");
        }

        @Test
        @DisplayName("path parameters: both the written and the parameter-free reading are available")
        void pathParameters() {
            assertEquals("/private;x=1/secret", CrawlUrls.path("https://example.com/private;x=1/secret"));
            assertEquals("/private/secret", CrawlUrls.pathWithoutParameters("https://example.com/private;x=1/secret"));
            assertEquals("/private/secret?a=1", CrawlUrls.pathAndQueryWithoutParameters("https://example.com/private;x=1/secret?a=1"));
            assertEquals("/docs/a", CrawlUrls.pathWithoutParameters("https://example.com/docs/a"));
            assertEquals("/", CrawlUrls.path("https://example.com/%2e%2e/%2e%2e/"));
            assertEquals("/café/", CrawlUrls.path("https://example.com/caf%C3%A9/"), "other encodings still decode");
            assertEquals("/users/evil?x=1", CrawlUrls.pathAndQuery("https://example.com/docs/%2e%2e/users/evil?x=1"));
            assertEquals("/caf%C3%A9/", CrawlUrls.pathAndQuery("https://example.com/caf%C3%A9/"), "robots keeps the wire encoding");
        }

        @Test
        @DisplayName("an encoded slash or backslash makes the path ambiguous, so it has none")
        void encodedSeparatorsAreAmbiguous() {
            assertNull(CrawlUrls.path("https://example.com/docs/..%2fusers/evil"));
            assertNull(CrawlUrls.path("https://example.com/docs/..%5Cusers/evil"));
            assertNull(CrawlUrls.canonicalRawPath("/a%2Fb"));
        }

        @Test
        @DisplayName("scheme and port must match the seed, except an http seed upgraded to https")
        void schemeAndPort() {
            assertTrue(CrawlUrls.isSameSchemeAndPort("https://example.com/a", "https://example.com:443/"));
            assertFalse(CrawlUrls.isSameSchemeAndPort("http://example.com/a", "https://example.com/"));
            assertFalse(CrawlUrls.isSameSchemeAndPort("https://example.com:8443/a", "https://example.com/"));
            assertTrue(CrawlUrls.isSameSchemeAndPort("https://example.com/a", "http://example.com/"));
            assertFalse(CrawlUrls.isSameSchemeAndPort("https://example.com:8443/a", "http://example.com/"));
            assertTrue(CrawlUrls.isSameSchemeAndPort("http://example.com:8080/a", "http://example.com:8080/"));
        }

        @Test
        @DisplayName("an https seed reads a plain-http link on the default port as https; anything else is unchanged")
        void upgradeToSeedScheme() {
            assertEquals("https://example.com/a?q=1#f", CrawlUrls.upgradeToSeedScheme("http://example.com/a?q=1#f", "https://example.com/"));
            assertEquals("https://example.com/a", CrawlUrls.upgradeToSeedScheme("HTTP://example.com:80/a", "https://example.com:443/"));
            assertEquals("https://u@example.com/a", CrawlUrls.upgradeToSeedScheme("http://u@example.com/a", "https://example.com/"));
            // The whole port goes, leading zeros included: cutting a fixed ":80" left ":0".
            assertEquals("https://example.com/a", CrawlUrls.upgradeToSeedScheme("http://example.com:0080/a", "https://example.com/"));
            assertEquals("https://u:p@example.com/a?b=:80",
                    CrawlUrls.upgradeToSeedScheme("http://u:p@example.com:0080/a?b=:80", "https://example.com/"));
            assertEquals("https://[::1]/a", CrawlUrls.upgradeToSeedScheme("http://[::1]:80/a", "https://[::1]/"));
            assertEquals("http://example.com:8080/a", CrawlUrls.upgradeToSeedScheme("http://example.com:8080/a", "https://example.com/"));
            assertEquals("http://example.com/a", CrawlUrls.upgradeToSeedScheme("http://example.com/a", "http://example.com/"));
            assertEquals("http://example.com/a", CrawlUrls.upgradeToSeedScheme("http://example.com/a", "https://example.com:8443/"));
            assertEquals("ftp://example.com/a", CrawlUrls.upgradeToSeedScheme("ftp://example.com/a", "https://example.com/"));
            assertNull(CrawlUrls.upgradeToSeedScheme(null, "https://example.com/"));
        }
    }

    @Test
    @DisplayName("a URL with characters the RFC forbids is encoded rather than dropped")
    void encodesIllegalCharacters() {
        // jsoup resolves href="my doc.html" without percent-encoding it, and the
        // single-argument URI constructor then refuses the space. The link used to
        // be discarded with no error and no counter, which silently excluded whole
        // sections of SharePoint and Confluence exports.
        String canonical = CrawlUrls.canonicalize("https://example.com/docs/my doc.html");

        assertTrue(CrawlUrls.isHttpScheme(canonical), "must still be a usable http URL: " + canonical);
        assertEquals("https://example.com/docs/my%20doc.html", canonical);
    }

    @Test
    @DisplayName("the URL to fetch is encoded the way the document id is, and loses its fragment")
    void fetchableEncodesLikeCanonicalize() {
        assertEquals("https://example.com/docs/my%20doc.html",
                CrawlUrls.fetchable("https://example.com/docs/my doc.html#section"));
        assertEquals("https://example.com/search?q=a%7Cb", CrawlUrls.fetchable("https://example.com/search?q=a|b"));
    }

    @Test
    @DisplayName("an already valid URL is fetched exactly as written, never encoded twice")
    void fetchableLeavesValidUrlsAlone() {
        // Unlike canonicalize, nothing is lowercased, reordered or stripped: the
        // server gets the URL the page linked to.
        String url = "https://Example.com/Docs/my%20doc.html?utm_source=x&b=2&a=1";

        assertEquals(url, CrawlUrls.fetchable(url));
    }

    @Test
    @DisplayName("a URL that cannot be parsed even encoded yields nothing to fetch")
    void fetchableRejectsUnparseable() {
        // A stray % is not a character encodeIllegal touches, and not a valid escape.
        assertEquals("", CrawlUrls.fetchable("https://example.com/50%off"));
        assertEquals("", CrawlUrls.fetchable(null));
        assertEquals("", CrawlUrls.fetchable("  "));
    }

    @Test
    @DisplayName("a pipe or a brace in a query survives canonicalization")
    void encodesIllegalQueryCharacters() {
        String canonical = CrawlUrls.canonicalize("https://example.com/search?q=a|b");

        assertTrue(CrawlUrls.isHttpScheme(canonical), canonical);
        assertTrue(canonical.startsWith("https://example.com/search?q=a"), canonical);
    }
}
