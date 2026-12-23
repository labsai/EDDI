/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SIGTERM against the packaged application: the HTTP server must stay open
 * through the readiness grace. Quarkus closes it before it fires
 * {@code ShutdownEvent}, so a drain that hangs on that event finishes its turns
 * with nobody left to answer, and the proxy in front turns them into 502s. Only
 * a real process shows this; the unit tests call the observers directly.
 */
@DisplayName("graceful shutdown keeps HTTP open")
class GracefulShutdownIT extends ContainerBaseIT {

    private static final String CHECK_NAME = "Graceful shutdown readiness check";

    @Test
    @Timeout(90)
    @DisplayName("after SIGTERM, readiness answers DOWN and other requests are still served during the grace")
    void httpAnswersDuringTheReadinessGrace() throws Exception {
        assertEquals(200, get("/q/health/ready").statusCode(), "ready before the signal");

        EDDI.getDockerClient().killContainerCmd(EDDI.getContainerId()).withSignal("TERM").exec();
        long signalled = System.nanoTime();

        boolean sawDown = false;
        long lastAnswerMillis = -1;
        int servedAfterDown = 0;
        // Default grace: 3 s. Ask until the server stops answering.
        while (elapsedMillis(signalled) < 60_000) {
            try {
                HttpResponse<String> ready = get("/q/health/ready");
                if (ready.statusCode() == 503 && "DOWN".equals(eddiCheckStatus(ready.body()))) {
                    sawDown = true;
                    if (get("/q/health/live").statusCode() == 200) {
                        servedAfterDown++;
                    }
                }
                lastAnswerMillis = elapsedMillis(signalled);
            } catch (IOException serverClosed) {
                break;
            }
            Thread.sleep(100);
        }

        assertTrue(sawDown, "no DOWN answer after SIGTERM: the HTTP server closed before the readiness grace");
        assertTrue(servedAfterDown > 0, "requests that still arrive during the grace are served");
        assertTrue(lastAnswerMillis >= 2_000,
                "the server must answer through the 3 s readiness grace, but its last answer came after " + lastAnswerMillis + " ms");
        assertTrue(lastAnswerMillis < 30_000, "with nothing in flight the server must close soon after the grace");
    }

    /**
     * EDDI's own check: Quarkus' built-in shutdown check turns the total to 503
     * too.
     */
    private static String eddiCheckStatus(String body) {
        return JsonPath.from(body).getString("checks.find { it.name == '" + CHECK_NAME + "' }.status");
    }

    private static long elapsedMillis(long sinceNanos) {
        return (System.nanoTime() - sinceNanos) / 1_000_000L;
    }

    /** A new client per request: no pooled connection hides a closed listener. */
    private static HttpResponse<String> get(String path) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var uri = URI.create("http://" + EDDI.getHost() + ":" + EDDI.getMappedPort(7070) + path);
            return client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
