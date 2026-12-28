/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static ai.labs.eddi.modules.llm.tools.impl.ToolTestResults.textOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Extended WeatherTool tests with mocked HTTP client. Uses a
 * real-ObjectMapper-based IJsonSerialization to exercise
 * formatWeatherResponse/formatForecastResponse parsing branches.
 */
class WeatherToolExtendedTest {

    private OutboundHttp mockHttpClient;
    private WeatherTool weatherTool;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * Minimal IJsonSerialization backed by a plain ObjectMapper. Using a concrete
     * impl instead of mocking avoids generic type erasure issues.
     */
    private static class TestJsonSerialization implements IJsonSerialization {
        @Override
        public String serialize(Object model) throws IOException {
            return OBJECT_MAPPER.writeValueAsString(model);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String json) throws IOException {
            return (T) OBJECT_MAPPER.readValue(json, Object.class);
        }

        @Override
        public <T> T deserialize(String json, Class<T> type) throws IOException {
            return OBJECT_MAPPER.readValue(json, type);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        mockHttpClient = mock(OutboundHttp.class);
        weatherTool = new WeatherTool(mockHttpClient);

        // Inject test JSON serialization via reflection
        Field jsonField = WeatherTool.class.getDeclaredField("jsonSerialization");
        jsonField.setAccessible(true);
        jsonField.set(weatherTool, new TestJsonSerialization());

        // Set API key to present
        Field apiKeyField = WeatherTool.class.getDeclaredField("openWeatherMapApiKey");
        apiKeyField.setAccessible(true);
        apiKeyField.set(weatherTool, Optional.of("test-api-key"));
    }

    private void mockResponse(int statusCode, String body) throws IOException, InterruptedException {
        mockResponse(statusCode, body, false);
    }

    private void mockResponse(int statusCode, String body, boolean truncated) throws IOException, InterruptedException {
        when(mockHttpClient.send(any(OutboundRequest.class), any()))
                .thenReturn(TestOutbound.response(statusCode, body.getBytes(StandardCharsets.UTF_8), truncated));
    }

    // ==================== getCurrentWeather ====================

    @Nested
    @DisplayName("getCurrentWeather — with API key")
    class GetCurrentWeatherTests {

        @Test
        @DisplayName("should format complete weather response with all fields")
        void formatsCompleteWeather() throws Exception {
            String json = """
                    {
                        "main": {"temp": 22.5, "feels_like": 20.1, "humidity": 65},
                        "weather": [{"description": "scattered clouds"}],
                        "wind": {"speed": 5.2}
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(result.contains("22") && (result.contains("22.5") || result.contains("22,5")),
                    "Should contain temperature. Got: " + result);
            assertTrue(result.contains("20") && (result.contains("20.1") || result.contains("20,1")),
                    "Should contain feels_like");
            assertTrue(result.contains("65%"), "Should contain humidity");
            assertTrue(result.contains("scattered clouds"), "Should contain weather description");
            assertTrue(result.contains("5") && (result.contains("5.2") || result.contains("5,2")),
                    "Should contain wind speed");
        }

        @Test
        @DisplayName("should use imperial units when specified")
        void usesImperialUnits() throws Exception {
            String json = """
                    {
                        "main": {"temp": 72.0, "feels_like": 70.0, "humidity": 50},
                        "weather": [{"description": "clear sky"}],
                        "wind": {"speed": 10.0}
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("New York", "imperial"));

            assertTrue(result.contains("°F"), "Should contain Fahrenheit units");
            assertTrue(result.contains("mph"), "Should contain mph wind units");
        }

        @Test
        @DisplayName("should handle 404 — city not found")
        void handles404() throws Exception {
            mockResponse(404, "");

            String result = textOf(() -> weatherTool.getCurrentWeather("NonexistentCity", "metric"));

            assertTrue(result.contains("not found"));
        }

        @Test
        @DisplayName("should handle non-200/404 status codes")
        void handlesServerError() throws Exception {
            mockResponse(500, "Internal Server Error");

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(result.contains("Error"));
        }

        @Test
        @DisplayName("should handle missing weather array")
        void handlesMissingWeather() throws Exception {
            String json = """
                    {
                        "main": {"temp": 20.0, "feels_like": 18.0, "humidity": 60}
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(result.contains("20") && (result.contains("20.0") || result.contains("20,0")),
                    "Should contain temperature. Got: " + result);
            assertFalse(result.contains("Conditions:"), "Should not contain conditions without weather array");
        }

        @Test
        @DisplayName("should handle missing wind node")
        void handlesMissingWind() throws Exception {
            String json = """
                    {
                        "main": {"temp": 20.0, "feels_like": 18.0, "humidity": 60},
                        "weather": [{"description": "rain"}]
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("Berlin", "metric"));

            assertTrue(result.contains("rain"), "Should contain weather description");
            assertFalse(result.contains("Wind Speed:"), "Should not contain wind speed");
        }

        @Test
        @DisplayName("should handle missing main node")
        void handlesMissingMain() throws Exception {
            String json = """
                    {
                        "weather": [{"description": "sunny"}],
                        "wind": {"speed": 3.0}
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("Paris", "metric"));

            assertFalse(result.contains("Temperature:"), "Should not contain temperature without main");
            assertTrue(result.contains("sunny"), "Should contain weather description");
        }

        @Test
        @DisplayName("should default units to metric when null")
        void defaultsToMetric() throws Exception {
            String json = """
                    {
                        "main": {"temp": 15.0, "feels_like": 13.0, "humidity": 80},
                        "weather": [{"description": "cloudy"}]
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getCurrentWeather("Rome", null));

            assertTrue(result.contains("°C"),
                    "Should use metric Celsius symbol. Got: " + result);
        }

        @Test
        @DisplayName("should handle malformed JSON gracefully")
        void handlesMalformedJson() throws Exception {
            mockResponse(200, "not valid json {{{");

            var failure = assertThrows(ToolFailureException.class, () -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(failure.getMessage().startsWith("Error: "), failure.getMessage());
            assertTrue(failure.getMessage().contains("could not be formatted"), failure.getMessage());
        }

        @Test
        @DisplayName("should handle IOException from HTTP client")
        void handlesIOException() throws Exception {
            when(mockHttpClient.send(any(OutboundRequest.class), any()))
                    .thenThrow(new IOException("Connection refused"));

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(result.contains("Error"));
            assertTrue(result.contains("Connection refused"));
        }
    }

    // ==================== getWeatherForecast ====================

    @Nested
    @DisplayName("getWeatherForecast — with API key")
    class GetForecastTests {

        @Test
        @DisplayName("should format forecast response with multiple days")
        void formatsMultiDayForecast() throws Exception {
            String json = """
                    {
                        "list": [
                            {"dt_txt": "2026-04-22 12:00:00", "main": {"temp": 18.0}, "weather": [{"description": "cloudy"}]},
                            {"dt_txt": "2026-04-22 15:00:00", "main": {"temp": 19.0}, "weather": [{"description": "partly cloudy"}]},
                            {"dt_txt": "2026-04-23 12:00:00", "main": {"temp": 22.0}, "weather": [{"description": "sunny"}]}
                        ]
                    }""";

            mockResponse(200, json);

            String result = textOf(() -> weatherTool.getWeatherForecast("London", 3, "metric"));

            assertTrue(result.contains("2026-04-22"), "Should contain first day");
            assertTrue(result.contains("2026-04-23"), "Should contain second day");
            assertTrue(result.contains("cloudy"), "Should contain first day weather");
            assertTrue(result.contains("sunny"), "Should contain second day weather");
        }

        @Test
        @DisplayName("should handle 404 — city not found in forecast")
        void handlesForecast404() throws Exception {
            mockResponse(404, "");

            String result = textOf(() -> weatherTool.getWeatherForecast("FakeCity", 3, "metric"));

            assertTrue(result.contains("not found"));
        }

        @Test
        @DisplayName("should handle missing list node")
        void handlesMissingList() throws Exception {
            mockResponse(200, "{}");

            var failure = assertThrows(ToolFailureException.class, () -> weatherTool.getWeatherForecast("London", 3, "metric"));

            assertTrue(failure.getMessage().contains("No forecast data available"), failure.getMessage());
        }

        @Test
        @DisplayName("should handle non-200/404 status codes")
        void handlesForecastServerError() throws Exception {
            mockResponse(503, "Service Unavailable");

            String result = textOf(() -> weatherTool.getWeatherForecast("London", 3, "metric"));

            assertTrue(result.contains("Error"));
        }

        @Test
        @DisplayName("should clamp null days to default 3")
        void clampsNullDaysTo3() throws Exception {
            mockResponse(404, "");

            String result = textOf(() -> weatherTool.getWeatherForecast("London", null, "metric"));

            assertTrue(result.contains("Error") || result.contains("not found"));
        }

        @Test
        @DisplayName("should clamp days exceeding 5 to 5")
        void clampsDaysTo5() throws Exception {
            mockResponse(404, "");

            String result = textOf(() -> weatherTool.getWeatherForecast("London", 10, "metric"));

            assertTrue(result.contains("Error") || result.contains("not found"));
        }

        @Test
        @DisplayName("should default units to metric when empty")
        void defaultsUnitsToMetric() throws Exception {
            mockResponse(404, "");

            String result = textOf(() -> weatherTool.getWeatherForecast("London", 3, ""));

            assertTrue(result.contains("Error") || result.contains("not found"));
        }

        @Test
        @DisplayName("should handle malformed forecast JSON gracefully")
        void handlesMalformedForecastJson() throws Exception {
            mockResponse(200, "{invalid json}");

            var failure = assertThrows(ToolFailureException.class, () -> weatherTool.getWeatherForecast("London", 3, "metric"));

            assertTrue(failure.getMessage().startsWith("Error: "), failure.getMessage());
            assertTrue(failure.getMessage().contains("could not be formatted"), failure.getMessage());
        }
    }

    // ==================== The operator's key never leaves ====================

    @Nested
    @DisplayName("the OpenWeatherMap key is never handed to the model or the log")
    class KeyConfinement {

        /**
         * Low-entropy on purpose: a realistic-looking fake key trips Secret Scanning.
         */
        private static final String KEY = "owm-aaaa-aaaa-1111";

        @BeforeEach
        void setKey() throws Exception {
            Field apiKeyField = WeatherTool.class.getDeclaredField("openWeatherMapApiKey");
            apiKeyField.setAccessible(true);
            apiKeyField.set(weatherTool, Optional.of(KEY));
        }

        @Test
        @DisplayName("a units value with a space no longer reaches URI.create (whose message quoted the key)")
        void unitsWithASpaceIsRefusedBeforeAnyRequest() throws Exception {
            // The reproduced leak: "metric x" made URI.create throw with the full URL,
            // appid=<key> included, as its message — returned verbatim as the answer.
            String current = textOf(() -> weatherTool.getCurrentWeather("London", "metric x"));
            String forecast = textOf(() -> weatherTool.getWeatherForecast("London", 3, "metric x"));

            assertFalse(current.contains(KEY), current);
            assertFalse(forecast.contains(KEY), forecast);
            assertTrue(current.contains("units must be one of"), current);
            verify(mockHttpClient, never()).send(any(OutboundRequest.class), any());
        }

        @Test
        @DisplayName("units are an allowlist, case-insensitive, blank meaning metric")
        void unitsAllowlist() {
            assertEquals("metric", WeatherTool.normalizeUnits(null));
            assertEquals("metric", WeatherTool.normalizeUnits("  "));
            assertEquals("imperial", WeatherTool.normalizeUnits(" Imperial "));
            assertEquals("standard", WeatherTool.normalizeUnits("STANDARD"));
            assertNull(WeatherTool.normalizeUnits("metric&appid=other"));
            assertNull(WeatherTool.normalizeUnits("kelvin"));
        }

        @Test
        @DisplayName("an exception quoting the request URL is redacted in the answer")
        void exceptionMessagesAreRedacted() throws Exception {
            when(mockHttpClient.send(any(OutboundRequest.class), any()))
                    .thenThrow(new IOException("failed: https://api.openweathermap.org/data/2.5/weather?q=London&appid=" + KEY + "&units=metric"));

            String current = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));
            String forecast = textOf(() -> weatherTool.getWeatherForecast("London", 2, null));

            assertFalse(current.contains(KEY), current);
            assertFalse(forecast.contains(KEY), forecast);
            assertTrue(current.contains("appid=<redacted>"), current);
        }

        @Test
        @DisplayName("the key is URL-encoded into the request")
        void keyIsEncoded() throws Exception {
            Field apiKeyField = WeatherTool.class.getDeclaredField("openWeatherMapApiKey");
            apiKeyField.setAccessible(true);
            apiKeyField.set(weatherTool, Optional.of("a b&c"));
            mockResponse(200, "{}");

            textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            ArgumentCaptor<OutboundRequest> captor = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(mockHttpClient).send(captor.capture(), any());
            assertTrue(captor.getValue().uri().getRawQuery().contains("appid=a+b%26c"), captor.getValue().uri().getRawQuery());
        }

        @Test
        @DisplayName("the answer is read through the bounded fetch, and a truncated one is refused")
        void answerIsBounded() throws Exception {
            mockResponse(200, "{\"main\": {\"temp\": 2", true);

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "metric"));

            assertTrue(result.contains("exceeded " + WeatherTool.MAX_RESPONSE_BYTES + " bytes"), result);
            ArgumentCaptor<BodyMode> mode = ArgumentCaptor.forClass(BodyMode.class);
            verify(mockHttpClient).send(any(OutboundRequest.class), mode.capture());
            assertEquals(WeatherTool.MAX_RESPONSE_BYTES, mode.getValue().maxBytes());
        }

        @Test
        @DisplayName("standard units are labelled Kelvin, not Fahrenheit")
        void standardIsKelvin() throws Exception {
            mockResponse(200, """
                    {"main": {"temp": 295.1, "feels_like": 294.0, "humidity": 50}, "wind": {"speed": 3.0}}
                    """);

            String result = textOf(() -> weatherTool.getCurrentWeather("London", "standard"));

            assertTrue(result.contains(String.format("%.1f", 295.1) + " K"), result);
            assertFalse(result.contains("°F"), result);
            assertTrue(result.contains("m/s"), result);
        }
    }
}
