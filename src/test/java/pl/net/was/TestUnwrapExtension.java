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

import com.fasterxml.jackson.core.JsonPointer;
import com.google.common.collect.ImmutableList;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.testing.TestingHttpClient;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.trino.spi.TrinoException;
import io.trino.spi.catalog.CatalogName;
import io.trino.spi.type.ArrayType;
import org.junit.jupiter.api.Test;
import pl.net.was.authentication.Authentication;
import pl.net.was.authentication.CatalogCredentials;
import pl.net.was.authentication.ExtraCredentialProvider;

import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Map;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.net.MediaType.JSON_UTF_8;
import static io.airlift.http.client.testing.TestingResponse.mockResponse;
import static io.trino.spi.connector.SchemaTableName.schemaTableName;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static pl.net.was.OpenApiErrorCode.OPENAPI_INVALID_SPEC;
import static pl.net.was.OpenApiSpec.SCHEMA_NAME;
import static pl.net.was.TestingOpenApiSpec.createSpec;

/**
 * Tests of the {@code x-unwrap} extension, which makes every element of an array in the response a row,
 * and decides if the other top-level fields of the response are visible columns.
 */
class TestUnwrapExtension
{
    private static final List<String> ROOT_COLUMNS = List.of("common1", "common2");
    private static final List<String> RESULT_COLUMNS = List.of("wrapped_common1", "wrapped_common2", "wrapped_common3");
    private static final List<String> ALL_COLUMNS = ImmutableList.<String>builder().addAll(ROOT_COLUMNS).addAll(RESULT_COLUMNS).build();
    private static final List<String> READ_COLUMNS = List.of("common1", "common2", "wrapped_common1", "wrapped_common2");
    private static final String OBJECT_RESPONSE =
            """
            {
              "common1": "a",
              "common2": "b",
              "rootArray": [
                {"wrappedCommon1": "x", "wrappedCommon2": 1, "wrappedCommon3": [{"wrappedChild1": "c1", "wrappedChild2": "c2"}]},
                {"wrappedCommon1": "y", "wrappedCommon2": 2, "wrappedCommon3": []}
              ]
            }
            """;
    private static final String ARRAY_RESPONSE =
            """
            [
              {"common1": "a", "common2": "b", "rootArray": [{"wrappedCommon1": "x", "wrappedCommon2": 1}]},
              {"common1": "c", "common2": "d", "rootArray": [{"wrappedCommon1": "y", "wrappedCommon2": 2}, {"wrappedCommon1": "z", "wrappedCommon2": 3}]},
              {"common1": "e", "common2": "f", "rootArray": null}
            ]
            """;
    private static final String INVALID_SPEC =
            """
            openapi: 3.0.3
            info:
              title: Items
              version: 1.0.0
            paths:
              /items:
                get:
                  responses:
                    "200":
                      description: Items
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              total:
                                type: integer
                              data:
                                type: object
                                properties:
                                  items:
                                    type: array
                                    items:
                                      $ref: "#/components/schemas/Item"
                              items:
                                type: array
                                items:
                                  $ref: "#/components/schemas/Item"
            %s
            components:
              schemas:
                Item:
                  type: object
                  properties:
                    name:
                      type: string
            """;

    /**
     * Top-level fields are visible columns when {@code includeRoot} is true or not set.
     */
    @Test
    void shouldIncludeRootFields()
    {
        OpenApiSpec spec = loadSpec();

        for (String table : List.of("unwrap", "unwrap_array", "unwrap_default", "unwrap_with_results_path")) {
            assertThat(getVisibleColumns(spec, table))
                    .as(table)
                    .containsExactlyElementsOf(ALL_COLUMNS);
        }
        assertThat(spec.getTables().get("unwrap"))
                .extracting(OpenApiColumn::getName, OpenApiColumn::getType)
                .startsWith(
                        tuple("common1", VARCHAR),
                        tuple("common2", VARCHAR),
                        tuple("wrapped_common1", VARCHAR),
                        tuple("wrapped_common2", INTEGER));
        assertThat(getColumn(spec, "unwrap", "wrapped_common3").getType()).isInstanceOf(ArrayType.class);
    }

    /**
     * Top-level fields are hidden columns, which can still be selected, when {@code includeRoot} is false.
     */
    @Test
    void shouldHideRootFields()
    {
        OpenApiSpec spec = loadSpec();

        for (String table : List.of("unwrap_wo_head", "unwrap_array_wo_head")) {
            assertThat(getVisibleColumns(spec, table))
                    .as(table)
                    .containsExactlyElementsOf(RESULT_COLUMNS);
            assertThat(spec.getTables().get(table))
                    .as(table)
                    .extracting(OpenApiColumn::getName)
                    .containsAll(ROOT_COLUMNS);
        }
    }

    /**
     * {@code resultParam} sets the pointer to the results, like {@code resultsPath}.
     */
    @Test
    void shouldReadResultsFromResultParam()
    {
        OpenApiSpec spec = loadSpec();

        assertThat(spec.getResultsPointers(schemaTableName(SCHEMA_NAME, "unwrap")))
                .containsExactly(Map.entry(new HttpPath(PathItem.HttpMethod.GET, "/unwrap"), JsonPointer.compile("/rootArray")));
        assertThat(spec.getResultsPointers(schemaTableName(SCHEMA_NAME, "unwrap_default")))
                .containsExactly(Map.entry(new HttpPath(PathItem.HttpMethod.GET, "/unwrapDefault"), JsonPointer.compile("/rootArray")));
        assertThat(spec.getResultsPointers(schemaTableName(SCHEMA_NAME, "unwrap_with_results_path")))
                .containsExactly(Map.entry(new HttpPath(PathItem.HttpMethod.GET, "/unwrapWithResultsPath"), JsonPointer.compile("/rootArray")));
    }

    /**
     * Every element of the results is a row with the values of the top-level fields of the response.
     */
    @Test
    void shouldCopyRootFieldsToEveryRow()
    {
        OpenApiSpec spec = loadSpec();

        for (String table : List.of("unwrap", "unwrap_wo_head")) {
            assertThat(readRows(spec, table, OBJECT_RESPONSE))
                    .as(table)
                    .containsExactly(
                            List.of("a", "b", "x", 1),
                            List.of("a", "b", "y", 2));
        }
    }

    /**
     * Every object of a response that is an array adds the rows of its own results.
     */
    @Test
    void shouldUnwrapEveryElementOfArrayResponse()
    {
        OpenApiSpec spec = loadSpec();

        for (String table : List.of("unwrap_array", "unwrap_array_wo_head")) {
            assertThat(readRows(spec, table, ARRAY_RESPONSE))
                    .as(table)
                    .containsExactly(
                            List.of("a", "b", "x", 1),
                            List.of("c", "d", "y", 2),
                            List.of("c", "d", "z", 3));
        }
    }

    /**
     * A spec with an invalid extension fails to load.
     */
    @Test
    void shouldRejectInvalidExtension()
    {
        assertInvalidSpec(
                """
                      x-unwrap: items
                """,
                "Invalid x-unwrap extension of GET /items: expected an object");
        assertInvalidSpec(
                """
                      x-unwrap:
                        includeRoot: true
                """,
                "Invalid x-unwrap extension of GET /items: resultParam is required");
        assertInvalidSpec(
                """
                      x-unwrap:
                        resultParam: " "
                """,
                "Invalid x-unwrap extension of GET /items: resultParam is required");
        assertInvalidSpec(
                """
                      x-unwrap:
                        resultParam: "$response.body#/items"
                        includeRoot: maybe
                """,
                "Invalid x-unwrap extension of GET /items: includeRoot must be true or false, got maybe");
        assertInvalidSpec(
                """
                      x-unwrap:
                        resultParam: "$response.body#/data/items"
                """,
                "Invalid value of resultParam of the x-unwrap extension of GET /items: $response.body#/data/items, it must point to a field of the top-level object");
        assertInvalidSpec(
                """
                      x-unwrap:
                        resultParam: "$response.body#/items"
                      x-trino:
                        resultsPath: "$response.body#/data/items"
                """,
                "Invalid x-unwrap extension of GET /items: resultParam must be the same as resultsPath of the x-trino extension, got $response.body#/items and $response.body#/data/items");
        assertInvalidSpec(
                """
                      x-unwrap:
                        resultParam: "$response.body#/missing"
                """,
                "Invalid value of resultsPath of GET /items: $response.body#/missing, the response has no field missing");
    }

    /**
     * The extension can be used with {@code resultsPath} of the {@code x-trino} extension pointing to the same field.
     */
    @Test
    void shouldAcceptTheSameResultsPathInBothExtensions()
    {
        OpenApiSpec spec = parseSpec(INVALID_SPEC.formatted(
                """
                      x-unwrap:
                        resultParam: items
                        includeRoot: FALSE
                      x-trino:
                        resultsPath: "$response.body#/items"
                """));

        assertThat(getVisibleColumns(spec, "items")).containsExactly("name");
        assertThat(spec.getTables().get("items"))
                .extracting(OpenApiColumn::getName)
                .contains("total", "data");
    }

    /**
     * Asserts that the spec with the extension fails to load with the message.
     */
    private static void assertInvalidSpec(String extension, String message)
    {
        assertThatThrownBy(() -> parseSpec(INVALID_SPEC.formatted(extension)))
                .isInstanceOfSatisfying(TrinoException.class, e -> assertThat(e.getErrorCode()).isEqualTo(OPENAPI_INVALID_SPEC.toErrorCode()))
                .hasMessage(message);
    }

    /**
     * Returns the names of the columns of the table that are not hidden.
     */
    private static List<String> getVisibleColumns(OpenApiSpec spec, String table)
    {
        return spec.getTables().get(table).stream()
                .filter(column -> !column.getMetadata().isHidden())
                .map(OpenApiColumn::getName)
                .collect(toImmutableList());
    }

    /**
     * Returns the column of the table.
     */
    private static OpenApiColumn getColumn(OpenApiSpec spec, String table, String name)
    {
        return spec.getTables().get(table).stream()
                .filter(column -> column.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Reads the rows of the table from the response, with the values of the columns in {@code READ_COLUMNS}.
     */
    private static List<List<Object>> readRows(OpenApiSpec spec, String table, String response)
    {
        List<String> columnNames = spec.getTables().get(table).stream()
                .map(OpenApiColumn::getName)
                .collect(toImmutableList());
        OpenApiConfig config = new OpenApiConfig().setBaseUri(URI.create("http://localhost"));
        OpenApiClient client = newClient(config, spec, new TestingHttpClient(_ -> mockResponse(HttpStatus.OK, JSON_UTF_8, response)));
        Iterable<List<?>> rows = client.getRows(SESSION, new OpenApiSplit(spec.getTableHandle(schemaTableName(SCHEMA_NAME, table))), false);
        ImmutableList.Builder<List<Object>> result = ImmutableList.builder();
        for (List<?> row : rows) {
            result.add(READ_COLUMNS.stream()
                    .map(column -> row.get(columnNames.indexOf(column)))
                    .collect(toImmutableList()));
        }
        return result.build();
    }

    /**
     * Creates a client of the spec using the HTTP client.
     */
    private static OpenApiClient newClient(OpenApiConfig config, OpenApiSpec spec, TestingHttpClient httpClient)
    {
        OpenApiServers servers = new OpenApiServers(config, spec);
        return new OpenApiClient(config, new CatalogName("test"), httpClient, new Authentication(new CatalogCredentials(config), spec, servers, httpClient), new CatalogCredentials(config), new ExtraCredentialProvider(config), spec, servers);
    }

    /**
     * Loads the spec with the tables using the extension.
     */
    private static OpenApiSpec loadSpec()
    {
        URL specResource = requireNonNull(TestUnwrapExtension.class.getClassLoader().getResource("unwrap.yml"));
        return createSpec(new OpenApiConfig().setSpecLocation(specResource.getFile()));
    }

    /**
     * Parses the spec from its contents.
     */
    private static OpenApiSpec parseSpec(String spec)
    {
        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolveFully(true);
        SwaggerParseResult result = new OpenAPIV3Parser().readContents(spec, null, parseOptions);
        assertThat(result.getMessages()).isNullOrEmpty();
        return new OpenApiSpec(result.getOpenAPI(), "test", new TableMappingOptions(List.of(), false));
    }
}
