/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import org.apache.http.Header;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.RedirectStrategy;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.message.BasicHeader;
import org.apache.http.protocol.HttpContext;
import org.elasticsearch.client.RestClient;

import java.net.URI;

/**
 * Builds the Elasticsearch client of a vector store so that it never follows a
 * redirect.
 * <p>
 * Only the configured {@code serverUrl} is checked against the outbound target
 * policy. Elastic's {@code RestClientBuilder} leaves Apache HttpClient's
 * default redirect strategy in place, which turns a {@code 303} answer to any
 * request (a {@code 301}, {@code 302}, {@code 307} or {@code 308} to a GET or
 * HEAD) into a GET of whatever {@code Location} names, with the store's
 * {@code Authorization} header. The server an editor configures could therefore
 * send EDDI to an internal host or the cloud metadata service. Here a
 * {@code 3xx} is the final answer and fails the operation.
 * <p>
 * Authentication is what {@code ElasticsearchEmbeddingStore} sets up when it
 * builds the client itself, which it offers no way to adjust.
 */
final class NoRedirectElasticsearchClient {

    private static final RedirectStrategy NEVER = new RedirectStrategy() {
        @Override
        public boolean isRedirected(HttpRequest request, HttpResponse response, HttpContext context) {
            return false;
        }

        @Override
        public HttpUriRequest getRedirect(HttpRequest request, HttpResponse response, HttpContext context) {
            throw new IllegalStateException("The Elasticsearch vector store does not follow redirects");
        }
    };

    private NoRedirectElasticsearchClient() {
    }

    /**
     * @param serverUrl
     *            scheme, host and port. The host comes from the parser the address
     *            check uses; {@code HttpHost.create} would take a query or fragment
     *            as part of the name. A path is refused, not dropped
     * @param apiKey
     *            sent as {@code Authorization: Apikey …}; none when blank
     * @param userName
     *            basic authentication, answered on the server's challenge; none
     *            when blank
     */
    static RestClient create(String serverUrl, String apiKey, String userName, String password) {
        URI server = UrlValidationUtils.requirePlainEndpoint(serverUrl);
        if (!server.getRawPath().isEmpty() && !"/".equals(server.getRawPath())) {
            throw new IllegalArgumentException("elasticsearch storeParameters.serverUrl must not have a path");
        }
        CredentialsProvider credentials;
        if (isBlank(userName)) {
            credentials = null;
        } else {
            credentials = new BasicCredentialsProvider();
            credentials.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(userName, password));
        }
        var builder = RestClient.builder(new HttpHost(server.getHost(), server.getPort(), server.getScheme())).setHttpClientConfigCallback(http -> {
            // A strategy, not RequestConfig.redirectsEnabled: a request's own
            // configuration replaces the latter.
            http.setRedirectStrategy(NEVER);
            return credentials == null ? http : http.setDefaultCredentialsProvider(credentials);
        });
        if (!isBlank(apiKey)) {
            builder.setDefaultHeaders(new Header[]{new BasicHeader("Authorization", "Apikey " + apiKey)});
        }
        return builder.build();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
