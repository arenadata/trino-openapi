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

import io.swagger.v3.oas.models.Operation;
import io.trino.spi.TrinoException;

import java.util.Map;
import java.util.Optional;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static pl.net.was.OpenApiErrorCode.OPENAPI_INVALID_SPEC;

/**
 * The {@code x-unwrap} extension of an operation. Like {@code resultsPath} of the {@code x-trino} extension, it makes
 * every element of an array in the response a row, and it also decides whether the fields next to that array are
 * visible columns, with their values copied to every row, or hidden ones.
 */
record UnwrapExtension(String resultsPath, boolean includeRoot)
{
    static final String NAME = "x-unwrap";
    static final String RESULT_PARAM = "resultParam";

    private static final String INCLUDE_ROOT = "includeRoot";

    UnwrapExtension
    {
        requireNonNull(resultsPath, "resultsPath is null");
    }

    /**
     * Reads the extension declared in the operation, failing if it's not a valid one.
     */
    static Optional<UnwrapExtension> of(HttpPath httpPath, Operation operation)
    {
        Object extension = operation.getExtensions() == null ? null : operation.getExtensions().get(NAME);
        if (extension == null) {
            return Optional.empty();
        }
        if (!(extension instanceof Map<?, ?> properties)) {
            throw invalidExtension(httpPath, "expected an object");
        }
        if (!(properties.get(RESULT_PARAM) instanceof String resultsPath) || resultsPath.isBlank()) {
            throw invalidExtension(httpPath, format("%s is required", RESULT_PARAM));
        }
        return Optional.of(new UnwrapExtension(resultsPath, includesRoot(httpPath, properties.get(INCLUDE_ROOT))));
    }

    /**
     * Reads {@code includeRoot}, which is {@code true} when it's not set, and can be a boolean or a string.
     */
    private static boolean includesRoot(HttpPath httpPath, Object value)
    {
        if (value == null) {
            return true;
        }
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        if (value instanceof String text && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false"))) {
            return Boolean.parseBoolean(text);
        }
        throw invalidExtension(httpPath, format("%s must be true or false, got %s", INCLUDE_ROOT, value));
    }

    /**
     * Creates the error reported when the extension of the operation can't be used.
     */
    private static TrinoException invalidExtension(HttpPath httpPath, String reason)
    {
        return new TrinoException(OPENAPI_INVALID_SPEC, format("Invalid %s extension of %s: %s", NAME, httpPath, reason));
    }
}
