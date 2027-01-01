/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Weather service tool for retrieving current weather information. Supports
 * OpenWeatherMap API (free tier available). Uses IJsonSerialization for proper
 * JSON parsing.
 */
@ApplicationScoped
public class WeatherTool {
    private static final Logger LOGGER = Logger.getLogger(WeatherTool.class);

    /** The unit systems OpenWeatherMap accepts. */
    static final Set<String> SUPPORTED_UNITS = Set.of("metric", "imperial", "standard");

    /** Ceiling on an OpenWeatherMap answer; a forecast is a few kilobytes. */
    static final long MAX_RESPONSE_BYTES = 1024L * 1024;

    private static final String UNSUPPORTED_UNITS = "Error: units must be one of metric, imperial or standard.";

    /**
     * The operator's key as it appears in a request URL. Anything quoting that URL,
     * an exception message above all, must pass through {@link #redact} before it
     * reaches the model or the log.
     */
    private static final Pattern APPID_PARAMETER = Pattern.compile("(?i)(appid=)[^&\\s\"']*");

    private final OutboundHttp http;

    @Inject
    IJsonSerialization jsonSerialization;

    @ConfigProperty(name = "eddi.tools.weather.openweathermap.api-key")
    Optional<String> openWeatherMapApiKey;

    @Inject
    public WeatherTool(OutboundHttp http) {
        this.http = http;
    }

    @Tool("Gets current weather information for a city. Returns temperature, conditions, humidity, and wind speed.")
    public String getCurrentWeather(@P("City name, optionally with country code, e.g. 'Vienna,AT'") String city,
                                    @P(value = "Unit system: metric (default), imperial or standard", required = false) String units) {

        if (openWeatherMapApiKey.isEmpty()) {
            return "Error: Weather API key not configured. Please set eddi.tools.weather.openweathermap.api-key in application.properties";
        }

        units = normalizeUnits(units);
        if (units == null) {
            return UNSUPPORTED_UNITS;
        }

        try {
            LOGGER.debugf("Getting weather for: %s", sanitize(city));

            String url = String.format("https://api.openweathermap.org/data/2.5/weather?q=%s&appid=%s&units=%s", encode(city),
                    encode(openWeatherMapApiKey.get()), units);

            OutboundResponse<byte[]> response = fetch(url);

            if (response.status() == 404) {
                return "Error: City '" + city + "' not found. Please check the city name.";
            }

            return formatWeatherResponse(bodyOf(response), city, units);

        } catch (Exception e) {
            // No throwable in the log call: its message and stack trace are exactly
            // what quotes the request URL, key included.
            String reason = redact(e.getMessage());
            LOGGER.warnf("Weather lookup failed for %s: %s: %s", sanitize(city), e.getClass().getSimpleName(), sanitize(reason));
            throw new ToolFailureException("Error: Could not retrieve weather information - " + reason);
        }
    }

    @Tool("Gets weather forecast for the next few days")
    public String getWeatherForecast(@P("City name, optionally with country code, e.g. 'Vienna,AT'") String city,
                                     @P(value = "Number of days to forecast, 1-5 (default 3)", required = false) Integer days,
                                     @P(value = "Unit system: metric (default), imperial or standard", required = false) String units) {

        if (openWeatherMapApiKey.isEmpty()) {
            return "Error: Weather API key not configured.";
        }

        units = normalizeUnits(units);
        if (units == null) {
            return UNSUPPORTED_UNITS;
        }

        if (days == null || days < 1) {
            days = 3;
        }
        if (days > 5) {
            days = 5;
        }

        try {
            LOGGER.debugf("Getting %d-day forecast for: %s", days, sanitize(city));

            String url = String.format("https://api.openweathermap.org/data/2.5/forecast?q=%s&appid=%s&units=%s&cnt=%d", encode(city),
                    encode(openWeatherMapApiKey.get()), units, days * 8);

            OutboundResponse<byte[]> response = fetch(url);

            if (response.status() == 404) {
                return "Error: City '" + city + "' not found.";
            }

            return formatForecastResponse(bodyOf(response), city, days, units);

        } catch (Exception e) {
            String reason = redact(e.getMessage());
            LOGGER.warnf("Weather forecast failed: %s: %s", e.getClass().getSimpleName(), sanitize(reason));
            throw new ToolFailureException("Error: Could not retrieve weather forecast - " + reason);
        }
    }

    /**
     * The model's {@code units} argument as one of {@link #SUPPORTED_UNITS}, blank
     * meaning metric, or {@code null} for anything else.
     * <p>
     * It used to go into the URL verbatim. A value with a space in it made
     * {@code URI.create} throw, and the exception's message (the whole URL,
     * {@code appid=<operator key>} and all) was handed back to the model as the
     * tool's answer and written to the log. An allowlist, not just encoding: the
     * value selects a unit system, so there is nothing else it may legitimately be.
     */
    static String normalizeUnits(String units) {
        if (units == null || units.isBlank()) {
            return "metric";
        }
        String normalized = units.trim().toLowerCase(Locale.ROOT);
        return SUPPORTED_UNITS.contains(normalized) ? normalized : null;
    }

    /**
     * {@code message} with any {@code appid=} value replaced. The belt to the
     * encoding's braces: whatever else an exception might quote (a URL in an I/O
     * error, say), the key does not leave with it.
     */
    static String redact(String message) {
        if (message == null) {
            return "unknown error";
        }
        return APPID_PARAMETER.matcher(message).replaceAll("$1<redacted>");
    }

    /**
     * {@code standard} is OpenWeatherMap's Kelvin; it used to be labelled as
     * Fahrenheit.
     */
    private static String temperatureUnit(String units) {
        return switch (units) {
            case "imperial" -> "°F";
            case "standard" -> " K";
            default -> "°C";
        };
    }

    /**
     * A GET of an OpenWeatherMap URL. The host is fixed, so the URL is trusted;
     * every redirect hop is still SSRF-checked. The body is capped at
     * {@link #MAX_RESPONSE_BYTES} as it is read.
     */
    private OutboundResponse<byte[]> fetch(String url) throws IOException, InterruptedException {
        return http.send(OutboundRequest.get(Profile.DEFAULT, URI.create(url))
                .ssrf(SsrfPolicy.HOPS_ONLY)
                .timeout(Duration.ofSeconds(10))
                .build(), BodyMode.bytes(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.TRUNCATE));
    }

    /**
     * The body of a 200 answer, read through {@link #fetch}. A body cut short at
     * {@link #MAX_RESPONSE_BYTES} or the read deadline is refused rather than
     * parsed as a fragment.
     */
    private static String bodyOf(OutboundResponse<byte[]> response) throws IOException {
        if (response.status() != 200) {
            throw new IOException("Weather API returned status: " + response.status());
        }
        if (response.truncated()) {
            throw new IOException("Weather API response exceeded " + MAX_RESPONSE_BYTES + " bytes or its read deadline");
        }
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String formatWeatherResponse(String jsonResponse, String city, String units) {
        try {
            JsonNode root = jsonSerialization.deserialize(jsonResponse, JsonNode.class);

            StringBuilder result = new StringBuilder();
            result.append("Current weather for ").append(city).append(":\n\n");

            JsonNode main = root.get("main");
            JsonNode weather = root.get("weather");
            JsonNode wind = root.get("wind");

            String tempUnit = temperatureUnit(units);
            String speedUnit = "imperial".equals(units) ? "mph" : "m/s";

            if (main != null) {
                double temp = main.get("temp").asDouble();
                double feelsLike = main.get("feels_like").asDouble();
                int humidity = main.get("humidity").asInt();

                result.append("Temperature: ").append(String.format("%.1f", temp)).append(tempUnit);
                result.append(" (feels like ").append(String.format("%.1f", feelsLike)).append(tempUnit).append(")\n");
                result.append("Humidity: ").append(humidity).append("%\n");
            }

            if (weather != null && weather.isArray() && !weather.isEmpty()) {
                String description = weather.get(0).get("description").asText();
                result.append("Conditions: ").append(description).append("\n");
            }

            if (wind != null) {
                double speed = wind.get("speed").asDouble();
                result.append("Wind Speed: ").append(String.format("%.1f", speed)).append(" ").append(speedUnit).append("\n");
            }

            LOGGER.debug("Weather data formatted for " + city);
            return result.toString();

        } catch (Exception e) {
            LOGGER.error("Error formatting weather response", e);
            throw unreadableAnswer(e);
        }
    }

    private String formatForecastResponse(String jsonResponse, String city, int days, String units) {
        try {
            JsonNode root = jsonSerialization.deserialize(jsonResponse, JsonNode.class);
            JsonNode list = root.get("list");

            if (list == null || !list.isArray()) {
                throw new IllegalStateException("No forecast data available");
            }

            StringBuilder result = new StringBuilder();
            result.append(days).append("-day forecast for ").append(city).append(":\n\n");

            String tempUnit = temperatureUnit(units);
            String lastDate = "";
            int count = 0;

            for (JsonNode forecast : list) {
                if (count >= days)
                    break;

                String dateTime = forecast.get("dt_txt").asText();
                String date = dateTime.substring(0, 10);

                if (!date.equals(lastDate)) {
                    if (count > 0)
                        result.append("\n");

                    JsonNode main = forecast.get("main");
                    JsonNode weather = forecast.get("weather");

                    double temp = main.get("temp").asDouble();
                    String description = weather.get(0).get("description").asText();

                    result.append("Day ").append(count + 1).append(" (").append(date).append("): ");
                    result.append(String.format("%.1f", temp)).append(tempUnit);
                    result.append(", ").append(description).append("\n");

                    lastDate = date;
                    count++;
                }
            }

            return result.toString();

        } catch (Exception e) {
            LOGGER.error("Error formatting forecast response", e);
            throw unreadableAnswer(e);
        }
    }

    /**
     * For the calling tool method, which reports it as a failure: nothing to cache.
     */
    private static IllegalStateException unreadableAnswer(Exception e) {
        return new IllegalStateException("the data was retrieved but could not be formatted: " + e.getMessage());
    }
}
