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
import io.trino.spi.connector.ConnectorInsertTableHandle;
import io.trino.spi.connector.ConnectorMergeSink;
import io.trino.spi.connector.ConnectorMergeTableHandle;
import io.trino.spi.connector.ConnectorOutputTableHandle;
import io.trino.spi.connector.ConnectorPageSink;
import io.trino.spi.connector.ConnectorPageSinkId;
import io.trino.spi.connector.ConnectorPageSinkProvider;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableCredentials;
import io.trino.spi.connector.ConnectorTransactionHandle;
import io.trino.spi.connector.MemoryContext;

import java.util.Optional;

public class OpenApiPageSinkProvider
        implements ConnectorPageSinkProvider
{
    private final SpecLoader specLoader;

    @Inject
    OpenApiPageSinkProvider(SpecLoader specLoader)
    {
        this.specLoader = specLoader;
    }

    @Override
    public ConnectorPageSink createPageSink(ConnectorTransactionHandle transactionHandle, ConnectorSession session, ConnectorOutputTableHandle tableHandle, Optional<ConnectorTableCredentials> tableCredentials, ConnectorPageSinkId pageSinkId)
    {
        OpenApiOutputTableHandle table = (OpenApiOutputTableHandle) tableHandle;
        return new OpenApiPageSink(client(table), session, table);
    }

    @Override
    public ConnectorPageSink createPageSink(ConnectorTransactionHandle transactionHandle, ConnectorSession session, ConnectorInsertTableHandle tableHandle, Optional<ConnectorTableCredentials> tableCredentials, ConnectorPageSinkId pageSinkId)
    {
        OpenApiOutputTableHandle table = (OpenApiOutputTableHandle) tableHandle;
        return new OpenApiPageSink(client(table), session, table);
    }

    @Override
    public ConnectorMergeSink createMergeSink(ConnectorTransactionHandle transactionHandle, ConnectorSession session, ConnectorMergeTableHandle tableHandle, Optional<ConnectorTableCredentials> tableCredentials, ConnectorPageSinkId pageSinkId, MemoryContext memoryContext)
    {
        OpenApiOutputTableHandle table = (OpenApiOutputTableHandle) tableHandle;
        return new OpenApiMergeSink(client(table), session, table);
    }

    /**
     * Returns the client of the spec the written table was planned with, see {@link SpecLoader}.
     */
    private OpenApiClient client(OpenApiOutputTableHandle tableHandle)
    {
        return specLoader.forTable(tableHandle.getTableHandle()).client();
    }
}
