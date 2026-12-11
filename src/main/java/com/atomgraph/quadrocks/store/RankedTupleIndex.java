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
 */
final class RankedTupleIndex extends TupleIndexWrapper {

    private final boolean preferred;

    RankedTupleIndex(TupleIndex index, boolean preferred) {
        super(index);
        this.preferred = preferred;
    }

    @Override
    public int weight(Tuple<NodeId> pattern) {
        int weight = index.weight(pattern);
        boolean partial = weight > 0 && weight < index.getTupleLength();
        return ( preferred && partial ) ? 2 * weight + 1 : 2 * weight;
    }
}
