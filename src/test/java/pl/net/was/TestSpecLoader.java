/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package pl.net.was;

import com.sun.net.httpserver.HttpServer;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.Connector;
import io.trino.spi.connector.ConnectorMetadata;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.SchemaTableName;
import io.trino.testing.TestingConnectorContext;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static io.trino.spi.connector.SchemaTableName.schemaTableName;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static pl.net.was.OpenApiErrorCode.OPENAPI_HTTP_ERROR;
import static pl.net.was.OpenApiErrorCode.OPENAPI_SPEC_MISMATCH;
import static pl.net.was.OpenApiSpec.SCHEMA_NAME;

/**
 * Tests that the spec is loaded when it's first needed, and loaded again when its info.version changes.
 */
@TestInstance(PER_CLASS)
class TestSpecLoader
{
    private static final String SPEC_PATH = "/openapi.yaml";
    private static final String TABLE_PATH =
            """
              /%s:
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: array
                            items:
                              type: object
                              properties:
                                id:
                                  type: integer
            """;
    private static final ConnectorSession SESSION = TestingConnectorSession.builder()
            .setPropertyMetadata(new OpenApiSessionProperties(new OpenApiConfig()).getSessionProperties())
            .build();

    private final Map<String, String> documents = new ConcurrentHashMap<>();
    private final Queue<Integer> failures = new ConcurrentLinkedQueue<>();
    private final List<Connector> connectors = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private URI serverUri;

    @BeforeAll
    void setUp()
            throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            Integer failure = failures.poll();
            String document = documents.get(exchange.getRequestURI().getPath());
            int status;
            if (failure != null) {
                status = failure;
            }
            else if (document == null) {
                status = 404;
            }
            else {
                status = 200;
            }
            byte[] bytes = (status == 200 ? document : "error").getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/yaml");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        serverUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterAll
    void tearDown()
    {
        server.stop(0);
    }

    @BeforeEach
    void reset()
    {
        documents.clear();
        failures.clear();
    }

    @AfterEach
    void shutdownConnectors()
    {
        connectors.forEach(Connector::shutdown);
        connectors.clear();
    }

    @Test
    void testCreatesCatalogWhileSpecIsMissing()
    {
        Connector connector = createConnector();

        assertThatThrownBy(() -> connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE))
                .isInstanceOfSatisfying(TrinoException.class, e -> assertThat(e.getErrorCode()).isEqualTo(OPENAPI_HTTP_ERROR.toErrorCode()))
                .hasMessage("Failed to fetch the OpenAPI spec from %s%s with HTTP 404", serverUri, SPEC_PATH);

        documents.put(SPEC_PATH, spec("1", "items"));
        assertThat(listTables(connector)).containsExactly("items");
    }

    @Test
    void testRetriesFetchingSpec()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector connector = createConnector();

        failures.add(503);
        assertThat(listTables(connector)).containsExactly("items");
        assertThat(failures).isEmpty();
    }

    @Test
    void testReloadsSpecWhenVersionChanges()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector connector = createConnector();
        assertThat(listTables(connector)).containsExactly("items");

        documents.put(SPEC_PATH, spec("2", "items", "orders"));
        assertThat(listTables(connector)).containsExactlyInAnyOrder("items", "orders");
    }

    @Test
    void testKeepsSpecWhenVersionIsSame()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector connector = createConnector();
        ConnectorMetadata metadata = connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE);

        documents.put(SPEC_PATH, spec("1", "items", "orders"));
        assertThat(connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE)).isSameAs(metadata);
        assertThat(listTables(connector)).containsExactly("items");
    }

    @Test
    void testFailsWhenSpecCannotBeFetchedAgain()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector connector = createConnector();
        assertThat(listTables(connector)).containsExactly("items");

        documents.remove(SPEC_PATH);
        assertThatThrownBy(() -> connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE))
                .isInstanceOfSatisfying(TrinoException.class, e -> assertThat(e.getErrorCode()).isEqualTo(OPENAPI_HTTP_ERROR.toErrorCode()))
                .hasMessage("Failed to fetch the OpenAPI spec from %s%s with HTTP 404", serverUri, SPEC_PATH);
    }

    @Test
    void testQueryUsesSpecItWasPlannedWith()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector connector = createConnector();
        OpenApiTableHandle items = tableHandle(connector, "items");

        documents.put(SPEC_PATH, spec("2", "items", "orders"));
        assertThat(listTables(connector)).containsExactlyInAnyOrder("items", "orders");

        assertThatCode(() -> createSplits(connector, items)).doesNotThrowAnyException();
    }

    @Test
    void testWorkerLoadsSpecOfCoordinator()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        Connector coordinator = createConnector();
        Connector worker = createConnector();
        OpenApiTableHandle items = tableHandle(coordinator, "items");
        createSplits(worker, items);

        documents.put(SPEC_PATH, spec("2", "items", "orders"));
        OpenApiTableHandle orders = tableHandle(coordinator, "orders");

        assertThatCode(() -> createSplits(worker, orders)).doesNotThrowAnyException();
        assertThatCode(() -> createSplits(worker, items)).doesNotThrowAnyException();
    }

    @Test
    void testWorkerFailsTablePlannedWithOtherSpecOfSameVersion()
    {
        documents.put(SPEC_PATH, spec("1", "items"));
        OpenApiTableHandle items = tableHandle(createConnector(), "items");

        documents.put(SPEC_PATH, spec("1", "items", "orders"));
        Connector worker = createConnector();

        assertThatThrownBy(() -> createSplits(worker, items))
                .isInstanceOfSatisfying(TrinoException.class, e -> assertThat(e.getErrorCode()).isEqualTo(OPENAPI_SPEC_MISMATCH.toErrorCode()));
    }

    private Connector createConnector()
    {
        Connector connector = new OpenApiConnectorFactory().create(
                "test",
                Map.of(
                        "spec-location", serverUri + SPEC_PATH,
                        "max-retries", "2",
                        "retry-initial-delay", "0ms"),
                new TestingConnectorContext());
        connectors.add(connector);
        return connector;
    }

    private static String spec(String version, String... tables)
    {
        String header =
                """
                openapi: 3.0.0
                info:
                  title: test
                  version: '%s'
                servers:
                  - url: https://api.example.com
                paths:
                """.formatted(version);
        return header + Stream.of(tables)
                .map(TABLE_PATH::formatted)
                .collect(joining());
    }

    private static List<String> listTables(Connector connector)
    {
        return connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE).listTables(SESSION, Optional.empty()).stream()
                .map(SchemaTableName::getTableName)
                .toList();
    }

    private static OpenApiTableHandle tableHandle(Connector connector, String tableName)
    {
        return (OpenApiTableHandle) connector.getMetadata(SESSION, OpenApiTransactionHandle.INSTANCE)
                .getTableHandle(SESSION, schemaTableName(SCHEMA_NAME, tableName), Optional.empty(), Optional.empty());
    }

    private static void createSplits(Connector connector, OpenApiTableHandle table)
    {
        connector.getSplitManager().getSplits(OpenApiTransactionHandle.INSTANCE, SESSION, table, Set.of(), Constraint.alwaysTrue()).close();
    }
}
