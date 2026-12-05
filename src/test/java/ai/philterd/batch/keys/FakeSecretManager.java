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
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.CRC32C;

/**
 * A local server answering {@code versions.access} as Google Secret Manager's REST API does, for one secret. The
 * highest version number is {@code latest}. The resolved name it returns carries a project number, as Secret
 * Manager's does.
 */
public final class FakeSecretManager implements AutoCloseable {

    public static final String NAME = "projects/example-project/secrets/philter-batch-pseudonymization";

    /** The versions, by number. */
    public final Map<String, String> versions = new ConcurrentHashMap<>();
    /** The paths requested. */
    public final List<String> paths = new CopyOnWriteArrayList<>();
    /** Each request's Authorization header, or "null". */
    public final List<String> authorizations = new CopyOnWriteArrayList<>();
    /** Whether to send a checksum that does not match the data. */
    public volatile boolean corrupt;

    private final HttpServer server;

    public FakeSecretManager() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getPath();
            paths.add(path);
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            final String prefix = "/v1/" + NAME + "/versions/";
            String version = path.startsWith(prefix) && path.endsWith(":access")
                    ? path.substring(prefix.length(), path.length() - ":access".length()) : "";
            if (version.equals("latest")) {
                version = versions.keySet().stream().max(Comparator.comparingInt(Integer::parseInt)).orElse("");
            }
            final String value = versions.get(version);
            final byte[] body;
            final int status;
            if (value == null) {
                status = 404;
                body = ("{\"error\":{\"code\":404,\"message\":\"Secret Version [" + path + "] not found.\","
                        + "\"status\":\"NOT_FOUND\"}}").getBytes(StandardCharsets.UTF_8);
            } else {
                final byte[] data = value.getBytes(StandardCharsets.UTF_8);
                final CRC32C crc = new CRC32C();
                crc.update(data);
                status = 200;
                body = ("{\"name\":\"projects/123456789012/secrets/philter-batch-pseudonymization/versions/"
                        + version + "\",\"payload\":{\"data\":\"" + Base64.getEncoder().encodeToString(data)
                        + "\",\"dataCrc32c\":\"" + (corrupt ? crc.getValue() + 1 : crc.getValue()) + "\"}}")
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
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
        return new GoogleSecretManagerSource(settings, () -> null);
    }

    @Override
    public void close() {
        server.stop(0);
    }

}
