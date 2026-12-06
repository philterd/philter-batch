/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.RunConfig;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A local server answering Get Secret as Azure Key Vault's REST API does, for one secret. The version added last is
 * the current one. The {@code id} it returns carries the vault's own URL, as Key Vault's does.
 */
public final class FakeKeyVault implements AutoCloseable {

    public static final String SECRET = "https://example-vault.vault.azure.net/secrets/philter-batch-pseudonymization";

    /** The versions, by identifier, in the order added. */
    public final Map<String, String> versions = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    /** The paths requested. */
    public final List<String> paths = new CopyOnWriteArrayList<>();
    /** Each request's Authorization header, or "null". */
    public final List<String> authorizations = new CopyOnWriteArrayList<>();
    /** Each request's query. */
    public final List<String> queries = new CopyOnWriteArrayList<>();
    /** Versions that answer as a disabled secret does. */
    public final List<String> disabled = new CopyOnWriteArrayList<>();

    private final HttpServer server;

    public FakeKeyVault() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getPath();
            paths.add(path);
            queries.add(String.valueOf(exchange.getRequestURI().getQuery()));
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            final String prefix = "/secrets/philter-batch-pseudonymization";
            String version = null;
            if (path.equals(prefix)) {
                synchronized (versions) {
                    version = versions.keySet().stream().reduce((a, b) -> b).orElse(null);
                }
            } else if (path.startsWith(prefix + "/")) {
                version = path.substring(prefix.length() + 1);
            }
            final String value = version == null ? null : versions.get(version);
            final byte[] body;
            final int status;
            if (version != null && disabled.contains(version)) {
                status = 403;
                body = ("{\"error\":{\"code\":\"Forbidden\",\"message\":\"Operation get is not allowed on a disabled "
                        + "secret.\",\"innererror\":{\"code\":\"SecretDisabled\"}}}").getBytes(StandardCharsets.UTF_8);
            } else if (value == null) {
                status = 404;
                body = ("{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"A secret with (name/id) " + path
                        + " was not found in this key vault.\"}}").getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                body = ("{\"value\":\"" + value + "\",\"id\":\"" + SECRET + "/" + version + "\",\"attributes\":{"
                        + "\"enabled\":true,\"created\":1764892800,\"updated\":1764892800,"
                        + "\"recoveryLevel\":\"Recoverable+Purgeable\"}}").getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** A source that reads from this server, sending no credentials. */
    public static SecretSource source(final RunConfig.Pseudonymization settings) {
        return new AzureKeyVaultSource(settings, scope -> null);
    }

    @Override
    public void close() {
        server.stop(0);
    }

}
