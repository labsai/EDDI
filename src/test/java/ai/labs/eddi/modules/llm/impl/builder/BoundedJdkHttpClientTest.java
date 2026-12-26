/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.builder;

import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodySubscribers;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Security review 2026-10-17, L13: an LLM provider response was read without
 * any size bound.
 */
@DisplayName("BoundedJdkHttpClient caps what one provider response may deliver")
class BoundedJdkHttpClientTest {

    private HttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/big", exchange -> {
            byte[] chunk = new byte[64 * 1024];
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 64; i++) { // 4 MB
                    out.write(chunk);
                }
            } catch (Exception ignored) {
                // the client hangs up once the cap is passed
            }
        });
        server.createContext("/small", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @Test
    @DisplayName("a response over the cap fails instead of being read into memory")
    void overTheCapFails() {
        var client = BoundedJdkHttpClient.builder(1024 * 1024).build();
        var request = HttpRequest.builder().method(HttpMethod.GET).url(url("/big")).build();

        var e = assertThrows(RuntimeException.class, () -> client.execute(request));
        boolean named = false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            named |= t.getMessage() != null && t.getMessage().contains("larger than 1048576 bytes");
        }
        assertTrue(named, String.valueOf(e));
    }

    @Test
    @DisplayName("a plain http request is sent as HTTP/1.1, without asking the server to upgrade, on every way to send")
    void plainHttpIsNotUpgraded() throws Exception {
        var upgrades = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();
        server.createContext("/version", exchange -> {
            upgrades.add(String.valueOf(exchange.getRequestHeaders().getFirst("Upgrade")));
            bodies.add(new String(exchange.getRequestBody().readAllBytes()) + exchange.getRequestHeaders().getFirst("X-Kept"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        var client = BoundedJdkHttpClient.builder(1024).build();
        var request = HttpRequest.builder().method(HttpMethod.POST).url(url("/version")).addHeader("X-Kept", "yes").body("b").build();
        client.execute(request);
        client.executeAsync(request).get(10, TimeUnit.SECONDS);

        var jdk = new BoundedJdkHttpClient.CappedBuilder(HttpClient.newBuilder(), 1024).build();
        var plain = java.net.http.HttpRequest.newBuilder(URI.create(url("/version"))).header("X-Kept", "yes")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("b")).build();
        jdk.sendAsync(plain, HttpResponse.BodyHandlers.discarding(), null).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("null", "null", "null"), upgrades);
        assertEquals(List.of("byes", "byes", "byes"), bodies);
    }

    @Test
    @DisplayName("https and a version somebody chose stay as they are")
    void otherVersionsAreKept() throws Exception {
        var delegate = mock(HttpClient.class);
        var https = java.net.http.HttpRequest.newBuilder(URI.create("https://model.example/v1")).build();
        var chosen = java.net.http.HttpRequest.newBuilder(URI.create("http://model.example/v1")).version(HttpClient.Version.HTTP_2).build();
        var plain = java.net.http.HttpRequest.newBuilder(URI.create("http://model.example/v1")).build();
        var client = new BoundedJdkHttpClient.CappedClient(delegate, 1024);
        client.send(https, HttpResponse.BodyHandlers.discarding());
        client.send(chosen, HttpResponse.BodyHandlers.discarding());
        verify(delegate).send(same(https), any());
        verify(delegate).send(same(chosen), any());

        var builder = mock(HttpClient.Builder.class);
        when(builder.build()).thenReturn(delegate);
        new BoundedJdkHttpClient.CappedBuilder(builder, 1024).version(HttpClient.Version.HTTP_2).build().send(plain,
                HttpResponse.BodyHandlers.discarding());
        verify(delegate).send(same(plain), any());
    }

    @Test
    @DisplayName("the request guard runs before every send, so a cached client re-checks its destination")
    void requestGuardRunsBeforeEverySend() {
        var guarded = new AtomicInteger();
        var client = BoundedJdkHttpClient.builder(1024 * 1024, uri -> {
            guarded.incrementAndGet();
            if (uri.getPath().startsWith("/blocked")) {
                throw new IllegalArgumentException("refused by policy");
            }
        }).build();

        assertEquals("{\"ok\":true}", client.execute(HttpRequest.builder().method(HttpMethod.GET).url(url("/small")).build()).body());
        var e = assertThrows(RuntimeException.class,
                () -> client.execute(HttpRequest.builder().method(HttpMethod.GET).url(url("/blocked")).build()));
        boolean named = false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            named |= t.getMessage() != null && t.getMessage().contains("refused by policy");
        }
        assertTrue(named, String.valueOf(e));
        assertEquals(2, guarded.get());
    }

    @Test
    @DisplayName("built with a target policy, a request to the metadata service is refused at send time")
    void targetPolicyRefusesMetadataAtSendTime() {
        var client = BoundedJdkHttpClient.builder(OutboundTargetPolicy.permissive()).build();
        var request = HttpRequest.builder().method(HttpMethod.GET).url("http://169.254.169.254/latest/meta-data/").build();

        assertThrows(RuntimeException.class, () -> client.execute(request));
    }

    @Test
    @DisplayName("a response under the cap is delivered unchanged")
    void underTheCapPasses() {
        var client = BoundedJdkHttpClient.builder(1024 * 1024).build();
        var request = HttpRequest.builder().method(HttpMethod.GET).url(url("/small")).build();

        assertEquals("{\"ok\":true}", client.execute(request).body());
    }

    @Test
    @DisplayName("the subscriber cancels the upstream and fails the body once past the cap")
    void subscriberCancelsPastTheCap() throws Exception {
        Flow.Subscription subscription = mock(Flow.Subscription.class);
        var capped = new BoundedJdkHttpClient.CappedSubscriber<>(BodySubscribers.ofByteArray(), 10);
        capped.onSubscribe(subscription);
        capped.onNext(List.of(ByteBuffer.wrap(new byte[6])));
        capped.onNext(List.of(ByteBuffer.wrap(new byte[6])));
        capped.onComplete();

        verify(subscription).cancel();
        var e = assertThrows(ExecutionException.class, () -> capped.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, e.getCause());

        var fine = new BoundedJdkHttpClient.CappedSubscriber<>(BodySubscribers.ofByteArray(), 10);
        fine.onSubscribe(mock(Flow.Subscription.class));
        fine.onNext(List.of(ByteBuffer.wrap(new byte[]{1, 2, 3})));
        fine.onComplete();
        assertArrayEquals(new byte[]{1, 2, 3}, fine.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }
}
