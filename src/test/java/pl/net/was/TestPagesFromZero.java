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

import com.google.common.collect.ImmutableList;
import io.airlift.http.client.HttpStatus;
import io.airlift.http.client.Response;
import io.airlift.http.client.testing.TestingHttpClient;
import io.trino.spi.catalog.CatalogName;
import org.junit.jupiter.api.Test;
import pl.net.was.authentication.Authentication;
import pl.net.was.authentication.CatalogCredentials;
import pl.net.was.authentication.ExtraCredentialProvider;

import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import static com.google.common.net.MediaType.JSON_UTF_8;
import static io.airlift.http.client.testing.TestingResponse.mockResponse;
import static io.trino.spi.connector.SchemaTableName.schemaTableName;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static java.util.Collections.nCopies;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static pl.net.was.OpenApiSpec.SCHEMA_NAME;
import static pl.net.was.TestingOpenApiSpec.createSpec;

/**
 * Tests of requesting pages numbered from 0, the way Spring Data APIs count them.
 */
class TestPagesFromZero
{
    /**
     * Pages read one after another are requested from page 0.
     */
    @Test
    void shouldRequestPagesFromZero()
    {
        List<String> requests = new ArrayList<>();
        OpenApiSpec spec = loadSpec();
        OpenApiClient client = newClient(spec, request -> {
            requests.add(request.getUri().getQuery());
            return page(15, requests.size() == 1 ? 10 : 5);
        });

        assertThat(ImmutableList.copyOf(client.getRows(SESSION, new OpenApiSplit(getTable(spec)), false))).hasSize(15);
        assertThat(requests).containsExactly("page=0", "page=1");
    }

    /**
     * The probe split strategy requests page 0, and creates splits of the next pages, numbered from 1.
     */
    @Test
    void shouldProbePagesFromZero()
    {
        List<String> requests = new ArrayList<>();
        OpenApiSpec spec = loadSpec();
        OpenApiTableHandle table = getTable(spec);
        OpenApiClient client = newClient(spec, request -> {
            requests.add(request.getUri().getQuery());
            return page(25, 10);
        });

        assertThat(client.getFirstPageWithTotals(table))
                .hasValueSatisfying(firstPage -> assertThat(getPageFilter(firstPage)).isEqualTo(0L));
        assertThat(client.getSplitsAfterFirstPage(SESSION, table, ProbeLimit.NONE, false))
                .extracting(split -> getPageFilter(split.getTableHandle()))
                .containsExactly(1L, 2L);
        assertThat(requests).containsExactly("page=0");
    }

    /**
     * Creates a response with a page of results and the total number of results.
     */
    private static Response page(int totalResults, int pageSize)
    {
        return mockResponse(HttpStatus.OK, JSON_UTF_8, "{\"total\": %d, \"results\": [%s]}".formatted(totalResults, String.join(", ", nCopies(pageSize, "{\"name\": \"a\"}"))));
    }

    /**
     * Creates a client of the spec, sending requests to the processor.
     */
    private static OpenApiClient newClient(OpenApiSpec spec, TestingHttpClient.Processor processor)
    {
        OpenApiConfig config = new OpenApiConfig().setBaseUri(URI.create("http://localhost"));
        TestingHttpClient httpClient = new TestingHttpClient(processor);
        OpenApiServers servers = new OpenApiServers(config, spec);
        return new OpenApiClient(config, new CatalogName("test"), httpClient, new Authentication(new CatalogCredentials(config), spec, servers, httpClient), new CatalogCredentials(config), new ExtraCredentialProvider(config), spec, servers);
    }

    /**
     * Returns the paged table of the spec.
     */
    private static OpenApiTableHandle getTable(OpenApiSpec spec)
    {
        return spec.getTableHandle(schemaTableName(SCHEMA_NAME, "items"));
    }

    /**
     * Returns the page number the table is restricted to.
     */
    private static Object getPageFilter(OpenApiTableHandle table)
    {
        return table.getConstraint().getDomains().orElseThrow().entrySet().stream()
                .filter(entry -> ((OpenApiColumnHandle) entry.getKey()).getName().equals("page"))
                .map(entry -> entry.getValue().getSingleValue())
                .findFirst()
                .orElseThrow();
    }

    /**
     * Loads the spec with the paged table.
     */
    private static OpenApiSpec loadSpec()
    {
        URL specResource = requireNonNull(TestPagesFromZero.class.getClassLoader().getResource("paged.yml"));
        return createSpec(new OpenApiConfig().setSpecLocation(specResource.getFile()));
    }
}
