package forge.neo.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Requests a fresh ticket from the configured provider for each cloud connection. */
public final class CloudAdmissionClient {
    private static final String API_PROPERTY = "neo.cloud.api";
    private static final String TOKEN_VARIABLE = "NEO_CLOUD_ACCESS_TOKEN";
    private static final String LOOPBACK_PROPERTY = "neo.cloud.allowLoopbackHttp";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_RESPONSE_BYTES = 4096;

    private CloudAdmissionClient() {}

    public static boolean isConfigured() {
        return !System.getProperty(API_PROPERTY, "").isBlank();
    }

    public static Supplier<String> tickets(final String address) {
        final boolean local = Boolean.getBoolean(LOOPBACK_PROPERTY);
        final String origin = System.getProperty(API_PROPERTY, "");
        final String issuer = System.getProperty("neo.cloud.oidc.issuer", "");
        if (!issuer.isBlank()) {
            return tickets(origin, CloudOidcSession.configured(issuer, local), local, address);
        }
        return tickets(origin, System.getenv(TOKEN_VARIABLE), local, address);
    }

    static Supplier<String> tickets(final String apiOrigin, final String accessToken,
                                    final boolean allowLoopbackHttp, final String address) {
        validateAccessToken(accessToken);
        return tickets(apiOrigin, () -> accessToken, allowLoopbackHttp, address);
    }

    private static Supplier<String> tickets(final String apiOrigin, final Supplier<String> accessTokens,
                                            final boolean allowLoopbackHttp, final String address) {
        final URI origin = parse(apiOrigin, "Invalid cloud API origin.");
        if (!trustedEndpoint(origin, allowLoopbackHttp) || !(emptyPath(origin) || "/".equals(origin.getRawPath()))) {
            throw new IllegalArgumentException("Configure an HTTPS cloud API origin.");
        }
        final URI game = gameAddress(address);
        final HttpClient client = httpClient(origin);
        final JsonObject requestBody = new JsonObject();
        requestBody.addProperty("address", address);
        return () -> {
            final String token = accessTokens.get();
            validateAccessToken(token);
            final HttpRequest request = HttpRequest.newBuilder(origin.resolve("/v1/admission"))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody.toString()))
                    .build();
            return fetchTicket(client, request, game);
        };
    }

    static JsonObject readResponse(final HttpClient client, final HttpRequest request,
                                   final int maxBytes, final String operation) {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final var future = client.sendAsync(request, response -> response.statusCode() == 200
                ? HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    if (bytes.length > maxBytes - body.size()) {
                        throw new IllegalStateException("Response was too large.");
                    }
                    body.writeBytes(bytes);
                })) : HttpResponse.BodySubscribers.discarding());
        try {
            final int status = future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            if (status != 200) {
                throw new IllegalStateException(operation + " was refused (" + status + ").");
            }
        } catch (final InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(operation + " was interrupted.");
        } catch (final ExecutionException | TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException(operation + " failed.");
        }

        try {
            final JsonElement response = JsonParser.parseString(body.toString(StandardCharsets.UTF_8));
            if (!response.isJsonObject()) {
                throw new IllegalStateException(operation + " returned an invalid response.");
            }
            return response.getAsJsonObject();
        } catch (final JsonParseException e) {
            throw new IllegalStateException(operation + " returned an invalid response.");
        }
    }

    private static String fetchTicket(final HttpClient client, final HttpRequest request, final URI game) {
        final JsonObject fields = readResponse(client, request, MAX_RESPONSE_BYTES, "Cloud admission request");
        try {
            final URI granted = gameAddress(readString(fields, "address"));
            final String ticket = readString(fields, "ticket");
            if (!game.getHost().equalsIgnoreCase(granted.getHost()) || game.getPort() != granted.getPort()
                    || !ticket.matches("[A-Za-z0-9_-]{43}")) {
                throw invalidResponse();
            }
            return ticket;
        } catch (final IllegalArgumentException e) {
            throw invalidResponse();
        }
    }

    static HttpClient httpClient(final URI endpoint) {
        final HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER);
        if ("http".equalsIgnoreCase(endpoint.getScheme())) {
            builder.proxy(HttpClient.Builder.NO_PROXY);
        }
        return builder.build();
    }

    static boolean trustedEndpoint(final URI endpoint, final boolean allowLoopbackHttp) {
        final String scheme = endpoint.getScheme();
        final boolean localHttp = "http".equalsIgnoreCase(scheme) && allowLoopbackHttp
                && ("127.0.0.1".equals(endpoint.getHost()) || "[::1]".equals(endpoint.getHost()));
        return hasEndpoint(endpoint) && (endpoint.getPort() == -1 || validPort(endpoint.getPort()))
                && ("https".equalsIgnoreCase(scheme) || localHttp);
    }

    static void validateAccessToken(final String token) {
        if (token == null || token.length() > 8192 || !token.matches("[A-Za-z0-9._~+/=-]+")) {
            throw new IllegalStateException("A cloud API access token is required.");
        }
    }

    private static String readString(final JsonObject object, final String name) {
        final JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalidResponse();
        }
        return value.getAsString();
    }

    private static URI gameAddress(final String address) {
        final String message = "Enter a cloud room address with an explicit port.";
        final URI uri = parse("https://" + address, message);
        if (!hasEndpoint(uri) || !validPort(uri.getPort()) || !emptyPath(uri)) {
            throw new IllegalArgumentException(message);
        }
        return uri;
    }

    private static boolean hasEndpoint(final URI uri) {
        return uri.getHost() != null && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    private static boolean emptyPath(final URI uri) {
        return uri.getRawPath() == null || uri.getRawPath().isEmpty();
    }

    private static boolean validPort(final int port) {
        return port > 0 && port <= 65535;
    }

    private static URI parse(final String value, final String message) {
        try {
            return URI.create(value);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(message);
        }
    }

    private static IllegalStateException invalidResponse() {
        return new IllegalStateException("Cloud admission response did not match this room.");
    }
}
