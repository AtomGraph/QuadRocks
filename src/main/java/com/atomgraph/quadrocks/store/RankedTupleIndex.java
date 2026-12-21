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

import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;
import org.apache.jena.tdb2.store.tupletable.TupleIndexWrapper;
import org.apache.jena.tdb2.store.tupletable.TupleTable;

/**
 * A tuple index that can be preferred over the other indexes that match a
 * pattern equally well.
 * <p>
 * {@link TupleTable} uses the index with the greatest weight for a pattern, which
 * is normally the number of leading terms the pattern fixes, and the first such
 * index in its list. Here the weight also says which index to use among equals,
 * so that the choice does not depend on the order of the list. Every index of a
 * table has to be wrapped, since the weights are only comparable with each other.
 * <p>
 * A pattern that fixes every term is left to the first index of the table, the
 * primary one: {@code TupleIndexRecord} returns the match for such a pattern in
 * the order of the index, which is only right for the primary index.
 * <p>
 * A quad index that does not end in the graph is never used for the union of the
 * named graphs. TDB makes the triples of the union distinct by dropping a triple
 * that is equal to the one before it, so the same triple in several graphs has to
 * come from the index together. Such a pattern has {@link NodeId#NodeIdAny} for its
 * graph; in {@code GRAPH ?g} an unbound graph is null.
 */
final class RankedTupleIndex extends TupleIndexWrapper {

    /** Position of the graph in a quad; patterns are in this order whatever the order of the index. */
    private static final int GRAPH = 0;

    private final boolean preferred;
    /** Whether the graph is neither first nor last in this index, as in PSGO. */
    private final boolean graphInside;

    RankedTupleIndex(TupleIndex index, boolean preferred) {
        super(index);
        this.preferred = preferred;
        int graph = index.getName().indexOf('G');
        this.graphInside = index.getTupleLength() == 4 && graph > 0 && graph < 3;
    }

    @Override
    public int weight(Tuple<NodeId> pattern) {
        if ( graphInside && NodeId.NodeIdAny.equals(pattern.get(GRAPH)) )
            return 0;
        int weight = index.weight(pattern);
        boolean partial = weight > 0 && weight < index.getTupleLength();
        return ( preferred && partial ) ? 2 * weight + 1 : 2 * weight;
    }
}
