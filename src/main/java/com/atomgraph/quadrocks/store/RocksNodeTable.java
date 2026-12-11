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
 *
 * See the NOTICE file distributed with this work for additional
 * information regarding copyright ownership.
 */

package com.atomgraph.quadrocks.store;

import org.apache.jena.atlas.lib.Bytes;
import org.apache.jena.dboe.index.Index;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.thrift.ThriftConvert;
import org.apache.jena.riot.thrift.wire.RDF_Term;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.NodeIdFactory;
import org.apache.jena.tdb2.store.nodetable.NodeTableNative;
import org.apache.thrift.TDeserializer;
import org.apache.thrift.TException;
import org.apache.thrift.TSerializer;
import org.apache.thrift.protocol.TCompactProtocol;
import org.rocksdb.ColumnFamilyHandle;
import com.atomgraph.quadrocks.QuadRocksException;

/**
 * A node table whose terms are stored in a RocksDB column family, keyed by
 * {@link NodeId}. NodeIds are consecutive numbers; terms are encoded as RDF Thrift.
 * <p>
 * The superclass maintains the term hash to NodeId index and serializes all
 * calls to {@link #writeNodeToTable} and {@link #readNodeFromTable}.
 */
public final class RocksNodeTable extends NodeTableNative {

    private final RocksTransactions transactions;
    private final ColumnFamilyHandle cf;
    // Not thread-safe; used only inside the superclass's synchronization.
    private final TSerializer serializer;
    private final TDeserializer deserializer;

    public RocksNodeTable(RocksTransactions transactions, ColumnFamilyHandle cf, Index nodeHashToId) {
        super(nodeHashToId);
        this.transactions = transactions;
        this.cf = cf;
        try {
            this.serializer = new TSerializer(new TCompactProtocol.Factory());
            this.deserializer = new TDeserializer(new TCompactProtocol.Factory());
        } catch (TException ex) {
            throw new QuadRocksException("Failed to set up the term codec", ex);
        }
    }

    @Override
    protected NodeId writeNodeToTable(Node node) {
        RocksTxn txn = transactions.current();
        long id = txn.allocate(cf);
        txn.put(cf, Bytes.packLong(id), encode(node));
        return NodeIdFactory.createPtr(id);
    }

    @Override
    protected Node readNodeFromTable(NodeId id) {
        byte[] bytes = transactions.current().get(cf, Bytes.packLong(id.getPtrLocation()));
        return bytes == null ? null : decode(bytes);
    }

    private byte[] encode(Node node) {
        try {
            return serializer.serialize(ThriftConvert.convert(node, false));
        } catch (TException ex) {
            throw new QuadRocksException("Failed to encode " + node, ex);
        }
    }

    private Node decode(byte[] bytes) {
        try {
            RDF_Term term = new RDF_Term();
            deserializer.deserialize(term, bytes);
            return ThriftConvert.convert(term);
        } catch (TException ex) {
            throw new QuadRocksException("Failed to decode a stored term", ex);
        }
    }

    @Override protected void syncSub() {}
    @Override protected void closeSub() {}
}
