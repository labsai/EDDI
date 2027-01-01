/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.ui;

import ai.labs.eddi.configs.branding.BrandRequest;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.utils.LogSanitizer;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;

/**
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestManagerResource implements IRestManagerResource {
    private static final Logger LOGGER = Logger.getLogger(RestManagerResource.class);
    private static final String SPA_CLIENT_ID = "eddi-frontend";
    static final String REFERRER_POLICY = "Referrer-Policy";
    static final String NO_REFERRER = "no-referrer";
    static final String ROBOTS = "X-Robots-Tag";
    static final String NOINDEX = "noindex, nofollow";

    /** Classpath prefix the Manager's static assets live under. */
    private static final String RESOURCE_BASE = "META-INF/resources";

    /**
     * Characters a Manager asset name may never contain.
     * <p>
     * {@code '\'} is in the set for a security reason, not a cosmetic one. A
     * classpath resource name is '/'-separated, so {@link #normalizeSlashPath}
     * splits on '/' alone and a backslash therefore stays inside a single segment —
     * {@code ..\..\..\pom.xml} pops nothing and would be handed to the classloader
     * intact. The previous {@code Paths.get(...).normalize()} guard did catch that
     * on Windows (where '\' is a separator) and not on Linux; rejecting the
     * character outright is the same answer on every operating system, which is
     * what this guard is supposed to give.
     */
    private static final String INVALID_PATH_CHARS = "<>|:*?\"\\\0";

    private final BrandedShellRenderer shellRenderer;

    @ConfigProperty(name = "eddi.keycloak.public.url")
    Optional<String> keycloakPublicUrl;

    @ConfigProperty(name = "quarkus.oidc.auth-server-url", defaultValue = "")
    String oidcAuthServerUrl;

    @ConfigProperty(name = "quarkus.oidc.tenant-enabled", defaultValue = "false")
    boolean oidcEnabled;

    @Inject
    public RestManagerResource(BrandedShellRenderer shellRenderer) {
        this.shellRenderer = shellRenderer;
    }

    @Override
    public Response fetchManagerResources() {
        return fetchManagerResources("/manage.html");
    }

    @Override
    public Response fetchAuthConfig() {
        return Response.ok(buildAuthConfigJs())
                .type("application/javascript")
                .header("Cache-Control", "no-cache, must-revalidate")
                .build();
    }

    @Override
    public Response fetchOwnerReportPage(HttpServerRequest request) {
        try {
            return ownerReportHeaders(serveManagerIndex(), request);
        } catch (IOException e) {
            LOGGER.error("Failed to serve the owner report page", e);
            throw new InternalServerErrorException("An error occurred while accessing the resource");
        }
    }

    @Override
    public Response fetchOwnerReportSubPage(HttpServerRequest request) {
        // Never a file: the same page, whatever follows. The rest is not even bound.
        return fetchOwnerReportPage(request);
    }

    /**
     * {@code Referrer-Policy: no-referrer} and {@code X-Robots-Tag: noindex} on the
     * owner report page. The deployment-wide
     * {@code quarkus.http.header.Referrer-Policy} is already on the Vert.x response
     * when this runs, so the value is <em>set</em> there, replacing it, rather than
     * added to the JAX-RS response as a second header (as
     * {@code RestSharedHealthReport} does for the report itself). Without a request
     * (unit tests) both go on the JAX-RS response.
     */
    static Response ownerReportHeaders(Response response, HttpServerRequest request) {
        if (request != null && request.response() != null) {
            request.response().headers().set(REFERRER_POLICY, NO_REFERRER).set(ROBOTS, NOINDEX);
            return response;
        }
        return Response.fromResponse(response).header(REFERRER_POLICY, NO_REFERRER).header(ROBOTS, NOINDEX).build();
    }

    @Override
    public Response fetchManagerResources(String path) {
        try {
            // Character check FIRST. It used to run after Paths.get, which on Windows
            // throws InvalidPathException (an IllegalArgumentException, so neither catch
            // below matched) for exactly the characters this loop is here to reject —
            // "/manage/a:b" answered 500 instead of the intended 403.
            // (No regex: CodeQL java/polynomial-redos.)
            for (char c : path.toCharArray()) {
                if (INVALID_PATH_CHARS.indexOf(c) >= 0) {
                    throw new SecurityException("Invalid characters in file path");
                }
            }

            // A classpath resource name is '/'-separated, always — it is not a
            // filesystem path. Paths.get(...).toString() rendered it with the platform
            // separator, so on Windows every lookup became "META-INF\resources\..."
            // which no classloader resolves: every existing file under /manage fell
            // through to manage.html, and the traversal guard's behaviour differed by
            // operating system.
            String normalized = normalizeSlashPath(path);

            // "/manage/" reaches this method through {path:.*} with an EMPTY path, and
            // normalizeSlashPath drops empty segments — so the lookup below became
            // getResourceAsStream("META-INF/resources/"), a DIRECTORY entry. A jar
            // classloader answers that with an open, empty stream rather than null, so
            // the fallback never ran and the browser got 200 with content-length 0
            // where it asked for the app. Any path that normalizes to nothing means
            // "the Manager", so serve it.
            if (normalized.isEmpty()) {
                return serveManagerIndex();
            }

            // A shell asked for by its file name (/manage/manage.html) is the
            // template with the brand placeholders in it: serve it rendered.
            Optional<BrandedShell> shell = BrandedShell.fromFileName(normalized);
            if (shell.isPresent()) {
                return serveShell(shell.get());
            }

            String resourcePath = RESOURCE_BASE + "/" + normalized;

            // Attempt to load the file from the resources folder
            InputStream fileStream = Thread.currentThread().getContextClassLoader().getResourceAsStream(resourcePath);

            // If the file doesn't exist, fallback to "manage.html"
            if (fileStream == null) {
                return serveManagerIndex();
            }

            // Return the file as a response
            return Response.ok(fileStream).build();

        } catch (SecurityException e) {
            LOGGER.error("Blocked resource access attempt: " + LogSanitizer.sanitize(path), e);
            throw new ForbiddenException("Access to the requested resource is forbidden");
        } catch (IOException e) {
            LOGGER.error("Failed to serve resource: " + LogSanitizer.sanitize(path), e);
            throw new InternalServerErrorException("An error occurred while accessing the resource");
        }
    }

    /** The SPA entry point — every deep link falls back to it. */
    private Response serveManagerIndex() throws IOException {
        return serveShell(BrandedShell.MANAGE);
    }

    private Response serveShell(BrandedShell shell) throws IOException {
        return shellRenderer.render(shell, BrandRequest.NONE)
                .map(page -> Response.ok(page, MediaType.TEXT_HTML_TYPE.withCharset("UTF-8")).build())
                .orElseThrow(() -> new IOException(shell.fileName() + " not found in META-INF/resources"));
    }

    /**
     * Collapse {@code .} and {@code ..} segments of a '/'-separated classpath
     * suffix, refusing any path that would climb above the base.
     * <p>
     * Deliberately string-based rather than {@code java.nio.file.Path}: this is a
     * classpath resource name, where the separator is always '/', and NIO also
     * brings platform-specific parsing (and {@code InvalidPathException}) that has
     * no business deciding whether a URL is safe.
     * <p>
     * Splitting on '/' alone is only safe because the caller has already rejected
     * every character in {@link #INVALID_PATH_CHARS}, backslash included — without
     * that, {@code ..\..\x} would survive as one segment that pops nothing.
     */
    private static String normalizeSlashPath(String path) {
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (segments.isEmpty()) {
                    throw new SecurityException("Directory traversal attempt detected");
                }
                segments.removeLast();
                continue;
            }
            segments.addLast(segment);
        }
        return String.join("/", segments);
    }

    private String buildAuthConfigJs() {
        JsGlobalScript script = JsGlobalScript.assign("__EDDI_AUTH__");
        if (!oidcEnabled) {
            return script.put("method", "none").toJs();
        }

        String url = keycloakPublicUrl.filter(s -> !s.isBlank()).orElse("");
        script.put("method", "keycloak");
        if (!url.isBlank()) {
            script.put("url", url);
        }
        return script.put("realm", extractRealm(oidcAuthServerUrl))
                .put("clientId", SPA_CLIENT_ID)
                .toJs();
    }

    private static String extractRealm(String authServerUrl) {
        if (authServerUrl == null || authServerUrl.isBlank()) {
            return "eddi";
        }
        int idx = authServerUrl.lastIndexOf("/realms/");
        if (idx >= 0) {
            String realm = authServerUrl.substring(idx + "/realms/".length());
            int end = realm.length();
            int slashIdx = realm.indexOf('/');
            int qIdx = realm.indexOf('?');
            int hashIdx = realm.indexOf('#');
            if (slashIdx >= 0) {
                end = Math.min(end, slashIdx);
            }
            if (qIdx >= 0) {
                end = Math.min(end, qIdx);
            }
            if (hashIdx >= 0) {
                end = Math.min(end, hashIdx);
            }
            return end > 0 ? realm.substring(0, end) : "eddi";
        }
        return "eddi";
    }
}
