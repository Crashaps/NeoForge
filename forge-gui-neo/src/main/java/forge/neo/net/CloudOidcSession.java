package forge.neo.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Native public-client flow. The rooms API validates the access token's identity and audience. */
final class CloudOidcSession implements Supplier<String> {
    private static final String CALLBACK_PATH = "/neo-cloud/callback";
    private static final int MAX_PROVIDER_RESPONSE_BYTES = 32 * 1024;
    private static final int BROWSER_TIMEOUT_SECONDS = 120;
    private static final SecureRandom RANDOM = new SecureRandom();

    @FunctionalInterface
    interface Browser {
        void open(URI uri) throws IOException;
    }

    private record Endpoints(URI authorize, URI token) {}
    private record Tokens(String access, String refresh, long started, long usableNanos) {}

    private final URI issuer;
    private final String clientId;
    private final String audience;
    private final String audienceParameter;
    private final boolean allowLoopbackHttp;
    private final Browser browser;
    private final LongSupplier clock;
    private final HttpClient http;
    private Endpoints endpoints;
    private Tokens tokens;

    static CloudOidcSession configured(final String issuer, final boolean allowLoopbackHttp) {
        return new CloudOidcSession(issuer, System.getProperty("neo.cloud.oidc.clientId", ""),
                System.getProperty("neo.cloud.oidc.audience", ""),
                System.getProperty("neo.cloud.oidc.audienceParameter", "audience"),
                allowLoopbackHttp, uri -> {
                    if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                        throw new IOException("The system browser is unavailable.");
                    }
                    Desktop.getDesktop().browse(uri);
                }, System::nanoTime);
    }

    CloudOidcSession(final String issuer, final String clientId, final String audience,
                     final String audienceParameter, final boolean allowLoopbackHttp,
                     final Browser browser, final LongSupplier clock) {
        this.issuer = endpoint(issuer, allowLoopbackHttp);
        if (clientId.isBlank() || audience.isBlank()
                || !("audience".equals(audienceParameter) || "resource".equals(audienceParameter)
                     || "none".equals(audienceParameter))) {
            throw new IllegalArgumentException("Configure the native cloud client ID and API audience.");
        }
        this.clientId = clientId;
        this.audience = audience;
        this.audienceParameter = audienceParameter;
        this.allowLoopbackHttp = allowLoopbackHttp;
        this.browser = browser;
        this.clock = clock;
        this.http = CloudAdmissionClient.httpClient(this.issuer);
    }

    @Override
    public synchronized String get() {
        if (endpoints == null) {
            endpoints = discover();
        }
        if (tokens == null) {
            tokens = signIn();
        } else if (clock.getAsLong() - tokens.started() >= tokens.usableNanos()) {
            if (tokens.refresh() == null) {
                throw new IllegalStateException("Cloud sign-in expired. Join again to renew it.");
            }
            tokens = exchange(Map.of("grant_type", "refresh_token", "client_id", clientId,
                    "refresh_token", tokens.refresh()), tokens.refresh());
        }
        return tokens.access();
    }

    private Endpoints discover() {
        final String base = issuer.toString().replaceFirst("/$", "");
        final HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/.well-known/openid-configuration"))
                .header("Accept", "application/json").GET().build();
        final JsonObject metadata = readProvider(request);
        if (!issuer.toString().equals(string(metadata, "issuer"))) {
            throw new IllegalStateException("Cloud sign-in issuer does not match its configuration.");
        }
        final JsonElement methods = metadata.get("code_challenge_methods_supported");
        if (methods != null && (!methods.isJsonArray() || !methods.getAsJsonArray().contains(
                new com.google.gson.JsonPrimitive("S256")))) {
            throw new IllegalStateException("Cloud sign-in provider must support PKCE S256.");
        }
        return new Endpoints(pinnedEndpoint(string(metadata, "authorization_endpoint")),
                pinnedEndpoint(string(metadata, "token_endpoint")));
    }

    private Tokens signIn() {
        final String state = randomValue();
        final String verifier = randomValue();
        final CompletableFuture<String> code = new CompletableFuture<>();
        final HttpServer callback;
        try {
            callback = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        } catch (final IOException e) {
            throw new IllegalStateException("Could not open the local cloud sign-in callback.");
        }
        final URI redirect = URI.create("http://127.0.0.1:" + callback.getAddress().getPort() + CALLBACK_PATH);
        try {
            callback.createContext(CALLBACK_PATH, exchange -> receive(exchange, redirect, state, code));
            callback.start();
            final Map<String, String> args = new LinkedHashMap<>();
            args.put("response_type", "code");
            args.put("client_id", clientId);
            args.put("redirect_uri", redirect.toString());
            args.put("scope", "openid offline_access");
            args.put("prompt", "consent");
            args.put("state", state);
            args.put("code_challenge", challenge(verifier));
            args.put("code_challenge_method", "S256");
            if (!"none".equals(audienceParameter)) {
                args.put(audienceParameter, audience);
            }
            browser.open(URI.create(endpoints.authorize() + "?" + form(args)));
            final String confirmed = code.get(BROWSER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return exchange(Map.of("grant_type", "authorization_code", "client_id", clientId,
                    "code", confirmed, "code_verifier", verifier, "redirect_uri", redirect.toString()), null);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Cloud sign-in was interrupted.");
        } catch (final ExecutionException | TimeoutException | IOException e) {
            throw new IllegalStateException("Cloud sign-in did not complete.");
        } finally {
            callback.stop(0);
        }
    }

    private void receive(final HttpExchange exchange, final URI redirect, final String state,
                         final CompletableFuture<String> code) throws IOException {
        try (exchange) {
            final URI request = exchange.getRequestURI();
            final String raw = request.getRawQuery();
            if (!"GET".equals(exchange.getRequestMethod()) || !CALLBACK_PATH.equals(request.getRawPath())
                    || request.isAbsolute() || request.getRawAuthority() != null
                    || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                    || !redirect.getRawAuthority().equals(exchange.getRequestHeaders().getFirst("Host"))
                    || raw == null || raw.length() > 4096 || code.isDone()) {
                respond(exchange, 400, "Invalid sign-in callback.");
                return;
            }
            final Map<String, String> query;
            try {
                query = parameters(raw);
            } catch (final IllegalArgumentException e) {
                respond(exchange, 400, "Invalid sign-in callback.");
                return;
            }
            if (!MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),
                    query.getOrDefault("state", "").getBytes(StandardCharsets.UTF_8))
                    || (query.containsKey("iss") && !issuer.toString().equals(query.get("iss")))) {
                respond(exchange, 400, "Invalid sign-in callback.");
                return;
            }
            final String received = query.get("code");
            if (query.containsKey("error") || received == null || received.isBlank()) {
                respond(exchange, 400, "Cloud sign-in was declined.");
                code.completeExceptionally(new IllegalStateException("Cloud sign-in was declined."));
                return;
            }
            respond(exchange, 200, "Sign-in completed. Return to NeoForge.");
            code.complete(received);
        }
    }

    private Tokens exchange(final Map<String, String> fields, final String oldRefresh) {
        final Map<String, String> params = new LinkedHashMap<>(fields);
        if ("resource".equals(audienceParameter)) {
            params.put("resource", audience);
        }
        final HttpRequest request = HttpRequest.newBuilder(endpoints.token())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form(params))).build();
        final JsonObject result = readProvider(request);
        final String access = string(result, "access_token");
        CloudAdmissionClient.validateAccessToken(access);
        if (!"Bearer".equalsIgnoreCase(string(result, "token_type"))) {
            throw new IllegalStateException("Cloud sign-in did not return a bearer access token.");
        }
        final JsonElement expires = result.get("expires_in");
        long seconds = 0;
        if (expires != null && expires.isJsonPrimitive() && expires.getAsJsonPrimitive().isNumber()) {
            try {
                seconds = expires.getAsBigDecimal().longValueExact();
            } catch (final ArithmeticException e) {
                throw new IllegalStateException("Cloud sign-in returned an invalid token lifetime.");
            }
        }
        if (seconds <= 0) {
            throw new IllegalStateException("Cloud sign-in did not return a valid token lifetime.");
        }
        seconds = Math.min(seconds, 86400L);
        final long usable = seconds - Math.min(30, seconds / 4);
        String refresh = oldRefresh;
        if (result.has("refresh_token")) {
            refresh = string(result, "refresh_token");
            if (refresh.length() > 8192) {
                throw new IllegalStateException("Cloud sign-in returned an invalid refresh token.");
            }
        }
        return new Tokens(access, refresh, clock.getAsLong(), TimeUnit.SECONDS.toNanos(usable));
    }

    private URI pinnedEndpoint(final String raw) {
        final URI uri = endpoint(raw, allowLoopbackHttp);
        if (!issuer.getScheme().equalsIgnoreCase(uri.getScheme())
                || !issuer.getHost().equalsIgnoreCase(uri.getHost()) || port(issuer) != port(uri)) {
            throw new IllegalStateException("Cloud sign-in endpoint is outside the configured issuer origin.");
        }
        return uri;
    }

    private static URI endpoint(final String raw, final boolean allowLoopbackHttp) {
        try {
            final URI uri = URI.create(raw);
            if (CloudAdmissionClient.trustedEndpoint(uri, allowLoopbackHttp)) {
                return uri;
            }
        } catch (final IllegalArgumentException e) {
            // Report a generic error without including the configured value.
        }
        throw new IllegalArgumentException("Configure a trusted HTTPS cloud sign-in issuer and endpoints.");
    }

    private static int port(final URI uri) {
        return uri.getPort() < 0 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
    }

    private JsonObject readProvider(final HttpRequest request) {
        return CloudAdmissionClient.readResponse(http, request, MAX_PROVIDER_RESPONSE_BYTES, "Cloud sign-in request");
    }

    private static String string(final JsonObject object, final String name) {
        final JsonElement field = object.get(name);
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()
                || field.getAsString().isBlank()) {
            throw new IllegalStateException("Cloud sign-in returned incomplete provider data.");
        }
        return field.getAsString();
    }

    private static String randomValue() {
        final byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(final String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("PKCE S256 is unavailable.");
        }
    }

    private static Map<String, String> parameters(final String raw) {
        final Map<String, String> values = new LinkedHashMap<>();
        for (final String pair : raw.split("&")) {
            final int equals = pair.indexOf('=');
            if (equals < 1) {
                throw new IllegalArgumentException();
            }
            final String key = URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8);
            final String value = URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            if (values.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException();
            }
        }
        return values;
    }

    private static String form(final Map<String, String> fields) {
        return fields.entrySet().stream().map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    private static void respond(final HttpExchange exchange, final int status, final String message) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        final byte[] payload = message.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, payload.length);
        exchange.getResponseBody().write(payload);
    }
}
