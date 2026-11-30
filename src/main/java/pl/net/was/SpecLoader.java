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

import com.google.inject.Inject;
import io.airlift.http.client.HttpClient;
import io.airlift.log.Logger;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.swagger.v3.parser.util.DeserializationUtils;
import io.trino.spi.catalog.CatalogName;
import pl.net.was.authentication.Authentication;
import pl.net.was.authentication.CatalogCredentials;
import pl.net.was.authentication.ExtraCredentialProvider;
import pl.net.was.authentication.OpenApiAuthenticationClient;
import pl.net.was.authentication.SpecLocationAuthentication;

import java.net.URI;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

/**
 * Loads the spec when it's first needed, instead of when the catalog starts, so the catalog can be created while the API is down,
 * and loads it again when its info.version changes, so new tables and columns can be used without restarting the catalog.
 * A query uses the spec it was planned with until it finishes, and a node that doesn't have that spec loads it before running the query.
 */
public class SpecLoader
{
    private static final Logger log = Logger.get(SpecLoader.class);

    private final OpenApiConfig config;
    private final CatalogName catalogName;
    private final CatalogCredentials catalogCredentials;
    private final ExtraCredentialProvider extraCredentialProvider;
    private final HttpClient specHttpClient;
    private final HttpClient httpClient;
    private final HttpClient authenticationHttpClient;
    private final String specLocation;
    private final Optional<URI> specUri;
    private final SpecFetcher specFetcher;

    private volatile LoadedSpec latestSpec;
    // queries planned before the spec changed still use it
    private volatile LoadedSpec previousSpec;

    @Inject
    public SpecLoader(
            OpenApiConfig config,
            CatalogName catalogName,
            CatalogCredentials catalogCredentials,
            ExtraCredentialProvider extraCredentialProvider,
            @ForOpenApiSpec HttpClient specHttpClient,
            @ForUnauthenticatedOpenApi HttpClient httpClient,
            @OpenApiAuthenticationClient HttpClient authenticationHttpClient)
    {
        this.config = requireNonNull(config, "config is null");
        this.catalogName = requireNonNull(catalogName, "catalogName is null");
        this.catalogCredentials = requireNonNull(catalogCredentials, "catalogCredentials is null");
        this.extraCredentialProvider = requireNonNull(extraCredentialProvider, "extraCredentialProvider is null");
        this.specHttpClient = requireNonNull(specHttpClient, "specHttpClient is null");
        this.httpClient = requireNonNull(httpClient, "httpClient is null");
        this.authenticationHttpClient = requireNonNull(authenticationHttpClient, "authenticationHttpClient is null");
        this.specLocation = config.getSpecLocation();
        this.specUri = OpenApiServers.getSpecUri(specLocation);
        this.specFetcher = new SpecFetcher(
                new UnchallengedResponseHttpClient(specHttpClient),
                new RetryOptions(config.getMaxRetries(), config.getRetryInitialDelay().toJavaTime(), config.getRetryMaxDelay().toJavaTime()),
                config.getSpecLocationAuthentication() == SpecLocationAuthentication.CATALOG ? Optional.of(catalogCredentials) : Optional.empty());
    }

    /**
     * Returns the latest spec, for planning a new query, loading it again if its info.version changed since it was last loaded.
     */
    public LoadedSpec latest()
    {
        Optional<String> version = fetchVersion();
        LoadedSpec latest = latestSpec;
        if (latest != null && latest.version().equals(version)) {
            return latest;
        }
        synchronized (this) {
            latest = latestSpec;
            if (latest != null && latest.version().equals(version)) {
                return latest;
            }
            LoadedSpec loaded = load(version);
            previousSpec = latest;
            latestSpec = loaded;
            return loaded;
        }
    }

    /**
     * Returns the spec the table was planned with, loading the latest spec if this node doesn't have it,
     * and fails if the latest spec is different too, like when the spec changed without changing its info.version.
     */
    public LoadedSpec forTable(OpenApiTableHandle table)
    {
        Optional<LoadedSpec> planned = Stream.of(latestSpec, previousSpec)
                .filter(Objects::nonNull)
                .filter(loaded -> loaded.spec().getSpecHash().equals(table.getSpecHash()))
                .findFirst();
        if (planned.isPresent()) {
            return planned.get();
        }
        LoadedSpec latest = latest();
        latest.spec().checkSameSpec(table);
        return latest;
    }

    /**
     * Reads info.version of the spec without resolving references, which is much faster than loading it.
     */
    private Optional<String> fetchVersion()
    {
        DeserializationUtils.getOptions().setMaxYamlCodePoints(Integer.MAX_VALUE);
        OpenAPIV3Parser parser = new OpenAPIV3Parser();
        ParseOptions parseOptions = new ParseOptions();
        SwaggerParseResult result = specUri
                .map(uri -> parser.readContents(specFetcher.fetch(uri), null, parseOptions, specLocation))
                .orElseGet(() -> parser.readLocation(specLocation, null, parseOptions));
        return Optional.ofNullable(result.getOpenAPI())
                .map(OpenAPI::getInfo)
                .map(Info::getVersion);
    }

    /**
     * Loads the spec and creates the components that depend on it.
     */
    private LoadedSpec load(Optional<String> version)
    {
        OpenApiSpec spec = new OpenApiSpec(config, catalogCredentials, specHttpClient);
        OpenApiServers servers = new OpenApiServers(config, spec);
        Authentication authentication = new Authentication(catalogCredentials, spec, servers, authenticationHttpClient);
        OpenApiClient client = new OpenApiClient(config, catalogName, httpClient, authentication, catalogCredentials, extraCredentialProvider, spec, servers);
        LoadedSpec loaded = new LoadedSpec(version, spec, new OpenApiMetadata(spec, config), client);
        log.info("Loaded the OpenAPI spec of catalog %s, version: %s", catalogName, version.orElse("unknown"));
        return loaded;
    }

    /**
     * One version of the spec, with the components that depend on it.
     */
    public record LoadedSpec(Optional<String> version, OpenApiSpec spec, OpenApiMetadata metadata, OpenApiClient client)
    {
        public LoadedSpec
        {
            requireNonNull(version, "version is null");
            requireNonNull(spec, "spec is null");
            requireNonNull(metadata, "metadata is null");
            requireNonNull(client, "client is null");
        }
    }
}
