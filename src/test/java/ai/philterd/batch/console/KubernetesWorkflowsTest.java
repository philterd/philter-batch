/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.console;

import ai.philterd.batch.config.ConfigException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KubernetesWorkflowsTest {

    @Test
    void namesWorkflowsAfterTheRun() {
        assertEquals("pilot-2026-11-", KubernetesWorkflows.namePrefix("pilot-2026-11"));
        assertEquals("run-a-b-", KubernetesWorkflows.namePrefix("Run_A.b"));
        assertEquals("run-", KubernetesWorkflows.namePrefix("___"));
        assertEquals(41, KubernetesWorkflows.namePrefix("a".repeat(64)).length());
    }

    @Test
    void submitsAWorkflowFromTheTemplate() {
        final JsonNode w = KubernetesWorkflows.workflow("pb-philter-batch", "pilot_2026");
        assertEquals("argoproj.io/v1alpha1", w.path("apiVersion").asText());
        assertEquals("Workflow", w.path("kind").asText());
        assertEquals("pilot-2026-", w.path("metadata").path("generateName").asText());
        assertEquals("pilot_2026", w.path("metadata").path("annotations").path("philterd.ai/run-id").asText());
        assertEquals("pb-philter-batch", w.path("spec").path("workflowTemplateRef").path("name").asText());
        final JsonNode p = w.path("spec").path("arguments").path("parameters").get(0);
        assertEquals("run-id", p.path("name").asText());
        assertEquals("pilot_2026", p.path("value").asText());
    }

    @Test
    void readsTheTemplatesWorkflowsNewestFirst() throws Exception {
        final JsonNode list = new ObjectMapper().readTree("""
                {"items":[
                  {"metadata":{"name":"a-1","annotations":{"philterd.ai/run-id":"a"}},
                   "spec":{"workflowTemplateRef":{"name":"t"}},
                   "status":{"phase":"Failed","startedAt":"2026-11-26T10:00:00Z","finishedAt":"2026-11-26T10:05:00Z",
                             "message":"child failed"}},
                  {"metadata":{"name":"a-2","labels":{"workflows.argoproj.io/workflow-template":"t"}},
                   "spec":{"arguments":{"parameters":[{"name":"run-id","value":"a"}]}},
                   "status":{"phase":"Running","startedAt":"2026-11-26T11:00:00Z"}},
                  {"metadata":{"name":"b-1","annotations":{"philterd.ai/run-id":"b"}},
                   "spec":{"workflowTemplateRef":{"name":"t"}}},
                  {"metadata":{"name":"other","annotations":{"philterd.ai/run-id":"a"}},
                   "spec":{"workflowTemplateRef":{"name":"another-template"}}}]}
                """);
        final List<Workflows.Info> all = KubernetesWorkflows.parse(list, "t");
        assertEquals(List.of("b-1", "a-2", "a-1"), all.stream().map(Workflows.Info::name).toList());
        final Workflows.Info failed = all.get(2);
        assertEquals("a", failed.runId());
        assertEquals("Failed", failed.phase());
        assertEquals(Instant.parse("2026-11-26T10:05:00Z"), failed.finished());
        assertEquals("child failed", failed.message());
        assertEquals(Map.of(), failed.interrupted(), "no nodes, no interruptions");
        assertFalse(failed.active());
        assertTrue(all.get(1).active());
        assertTrue(all.get(0).active(), "a workflow without a phase has just been submitted");
        assertEquals("a", all.get(1).runId(), "the run from the parameter when there is no annotation");

        final Workflows workflows = new Workflows() {
            @Override
            public String submit(final String runId) {
                return null;
            }

            @Override
            public List<Info> list() {
                return all;
            }
        };
        assertEquals(List.of("a-2", "a-1"), workflows.list("a").stream().map(Workflows.Info::name).toList());
    }

    @Test
    void refusesToStartOutsideACluster() {
        assertThrows(ConfigException.class, () -> KubernetesWorkflows.inCluster(name -> null));
    }

    @Test
    void callsTheKubernetesApiWithTheServiceAccountToken(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir)
            throws Exception {
        final java.nio.file.Path token = dir.resolve("token");
        java.nio.file.Files.writeString(token, "test-token\n");
        final List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> queries = new java.util.concurrent.CopyOnWriteArrayList<>();
        final com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().getFirst("Authorization") + " " + body);
            final String reply;
            final int status;
            queries.add(exchange.getRequestURI().getQuery());
            final String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/pods")) {
                final byte[] pods = ("{\"items\":[{\"metadata\":{\"name\":\"pilot-x7k2p-inventory-1\","
                        + "\"creationTimestamp\":\"2026-11-26T12:00:00Z\"},\"status\":{\"phase\":\"Succeeded\"}},"
                        + "{\"metadata\":{\"name\":\"pilot-x7k2p-work-2\",\"creationTimestamp\":\"2026-11-26T12:05:00Z\"},"
                        + "\"status\":{\"phase\":\"Running\"}}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, pods.length);
                exchange.getResponseBody().write(pods);
                exchange.close();
                return;
            }
            if (path.endsWith("/pilot-x7k2p-work-2/log")) {
                final byte[] log = "Shard 000001 done.\nShard 000002 done.\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, log.length);
                exchange.getResponseBody().write(log);
                exchange.close();
                return;
            }
            if (path.endsWith("/pilot-x7k2p-inventory-1/log")) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestURI().getPath().contains("/namespaces/denied/")) {
                status = 403;
                reply = "{\"kind\":\"Status\",\"message\":\"workflows is forbidden\"}";
            } else if ("POST".equals(exchange.getRequestMethod())) {
                status = 201;
                reply = "{\"metadata\":{\"name\":\"pilot-x7k2p\"}}";
            } else {
                status = 200;
                reply = "{\"items\":[{\"metadata\":{\"name\":\"pilot-x7k2p\",\"annotations\":"
                        + "{\"philterd.ai/run-id\":\"pilot\"}},\"spec\":{\"workflowTemplateRef\":{\"name\":\"t\"}},"
                        + "\"status\":{\"phase\":\"Running\",\"startedAt\":\"2026-11-26T12:00:00Z\"}}]}";
            }
            final byte[] bytes = reply.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            final java.net.URI api = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            final java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            final KubernetesWorkflows workflows = new KubernetesWorkflows(http, api, "pb", token, "t");
            assertEquals("pilot-x7k2p", workflows.submit("pilot"));
            assertTrue(seen.getFirst().startsWith("POST /apis/argoproj.io/v1alpha1/namespaces/pb/workflows "
                    + "Bearer test-token {"), seen.getFirst());
            assertTrue(seen.getFirst().contains("\"workflowTemplateRef\":{\"name\":\"t\"}"));
            final List<Workflows.Info> list = workflows.list("pilot");
            assertEquals(1, list.size());
            assertEquals("Running", list.getFirst().phase());
            // Pod logs: the workflow's pods by label, newest first, each one's main container's last lines.
            final List<Workflows.PodLog> logs = workflows.logs("pilot-x7k2p", 50);
            assertEquals(List.of("pilot-x7k2p-work-2", "pilot-x7k2p-inventory-1"),
                    logs.stream().map(Workflows.PodLog::pod).toList());
            assertEquals("Running", logs.getFirst().phase());
            assertEquals(List.of("Shard 000001 done.", "Shard 000002 done."), logs.getFirst().lines());
            assertEquals(List.of(), logs.get(1).lines(), "a log that cannot be read has no lines");
            assertTrue(seen.contains("GET /api/v1/namespaces/pb/pods Bearer test-token "), seen.toString());
            assertTrue(queries.contains("labelSelector=workflows.argoproj.io/workflow=pilot-x7k2p"), queries.toString());
            assertTrue(queries.contains("container=main&tailLines=50"), queries.toString());
            final ConfigException denied = assertThrows(ConfigException.class,
                    () -> new KubernetesWorkflows(http, api, "denied", token, "t").list());
            assertTrue(denied.getMessage().contains("(403): workflows is forbidden"), denied.getMessage());
            final ConfigException unreachable = assertThrows(ConfigException.class, () -> new KubernetesWorkflows(http,
                    java.net.URI.create("http://127.0.0.1:1"), "pb", token, "t").list());
            assertTrue(unreachable.getMessage().startsWith("Could not reach the Kubernetes API"));
        } finally {
            server.stop(0);
        }
    }

    /** Pod nodes as Argo records them; the messages are the ones seen on EKS. */
    private static final String NODES = """
            {"a":{"type":"Retry","templateName":"work","displayName":"work(0:0)","phase":"Running"},
             "b":{"type":"Pod","templateName":"work","displayName":"work(0:0)(0)","phase":"Error","message":"pod deleted"},
             "c":{"type":"Pod","templateName":"work","displayName":"work(1:1)(0)","phase":"Failed",
                  "message":"main: Error (exit code 4)","outputs":{"exitCode":"4"}},
             "d":{"type":"Pod","templateName":"work","phase":"Failed","outputs":{"exitCode":"143"}},
             "e":{"type":"Pod","templateName":"sample","phase":"Failed","outputs":{"exitCode":"7"}},
             "f":{"type":"Pod","templateName":"work","phase":"Failed","outputs":{"exitCode":"1"}},
             "g":{"type":"Pod","templateName":"finalize","phase":"Failed","outputs":{"exitCode":"5"}},
             "h":{"type":"Pod","templateName":"work","phase":"Succeeded","outputs":{"exitCode":"0"}},
             "i":{"type":"Pod","displayName":"work(2:2)(0)","phase":"Error",
                  "message":"Pod was terminated in response to imminent node shutdown."},
             "j":{"type":"Pod","templateName":"work","phase":"Running"},
             "k":{"type":"Pod","templateName":"work","phase":"Failed","message":"OOMKilled (exit code 137)",
                  "outputs":{"exitCode":"137"}},
             "l":{"type":"Pod","templateName":"work","phase":"Error","message":"ImagePullBackOff"}}
            """;

    @Test
    void countsTheWorkerAttemptsThatFailedByReason() throws Exception {
        final ObjectMapper json = new ObjectMapper();
        final Map<String, Integer> expected = Map.of(Workflows.STOPPED, 3, Workflows.OUT_OF_MEMORY, 1,
                Workflows.NO_SHARD_LEFT, 1, Workflows.STORE_UNAVAILABLE, 1, Workflows.OTHER, 2);
        assertEquals(expected, KubernetesWorkflows.interrupted(json.readTree("{\"nodes\":" + NODES + "}")));

        // A large workflow's nodes are compressed.
        final ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(NODES.getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(expected, KubernetesWorkflows.interrupted(json.readTree("{\"compressedNodes\":\""
                + Base64.getEncoder().encodeToString(gz.toByteArray()) + "\"}")));

        assertEquals(Map.of(), KubernetesWorkflows.interrupted(json.readTree("{}")), "just submitted");
        assertEquals(null, KubernetesWorkflows.interrupted(json.readTree("{\"offloadNodeStatusVersion\":\"v1\"}")),
                "offloaded to a database: not known");
        assertEquals(null, KubernetesWorkflows.interrupted(json.readTree("{\"compressedNodes\":\"bm90IGd6aXA=\"}")));

        final JsonNode list = json.readTree("{\"items\":[{\"metadata\":{\"name\":\"a-1\",\"annotations\":"
                + "{\"philterd.ai/run-id\":\"a\"}},\"spec\":{\"workflowTemplateRef\":{\"name\":\"t\"}},"
                + "\"status\":{\"phase\":\"Running\",\"nodes\":" + NODES + "}}]}");
        assertEquals(expected, KubernetesWorkflows.parse(list, "t").getFirst().interrupted());
    }

}
