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

package com.atomgraph.quadrocks.stress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.tupletable.TupleIndex;

/**
 * A sequence of write transactions whose effect is known exactly, for tests that
 * interrupt a writer or read beside one.
 * <p>
 * Step {@code n} records its number, adds the data of step {@code n} and deletes
 * the data of step {@code n - KEPT}. So the whole content of the dataset follows
 * from the number of the last step committed, and a dataset that holds anything
 * else has lost the atomicity or the isolation of a transaction.
 */
final class Workload {

    /** The data of this many steps is in the dataset at a time. */
    static final int KEPT = 3;

    private static final String NS = "http://example/";
    private static final Node STATE = NodeFactory.createURI("urn:quadrocks:state");
    private static final Node STEP = NodeFactory.createURI("urn:quadrocks:step");
    private static final Node LABEL = NodeFactory.createURI(NS + "label");
    private static final Node NEXT = NodeFactory.createURI(NS + "next");

    private final int nodeCycle;
    private final int largeEvery;
    private final int largeSize;

    /**
     * @param nodeCycle steps this far apart use the same subjects, which keeps the node table
     *     from growing in a long run; 0 for new subjects in every step, so that every
     *     transaction writes to the node table as well as to the indexes
     * @param largeEvery every step with a number divisible by this is a large one
     * @param largeSize the number of subjects of a large step; other steps have 1 to 200
     */
    Workload(int nodeCycle, int largeEvery, int largeSize) {
        if ( nodeCycle != 0 && nodeCycle <= KEPT )
            throw new IllegalArgumentException("Steps that are in the dataset together need different subjects");
        this.nodeCycle = nodeCycle;
        this.largeEvery = largeEvery;
        this.largeSize = largeSize;
    }

    int size(long n) {
        return n % largeEvery == 0 ? largeSize : 1 + (int)Math.floorMod(n * 2654435761L, 200L);
    }

    private Node subject(long n, int j) {
        return NodeFactory.createURI(NS + "s" + (nodeCycle == 0 ? n : n % nodeCycle) + "/" + j);
    }

    private static Node graph(int j) {
        return j % 3 == 0 ? NodeFactory.createURI(NS + "g" + (j / 3) % 4) : Quad.defaultGraphIRI;
    }

    private static Node integer(long value) {
        return NodeFactory.createLiteralDT(Long.toString(value), XSDDatatype.XSDinteger);
    }

    /** Only this quad of a subject names the step, so it tells the data of a step from that of a step a cycle away. */
    private Quad numbered(long n, int j) {
        return Quad.create(graph(j), subject(n, j), NodeFactory.createURI(NS + "p" + j % 7), integer(n));
    }

    /** The quads of subject {@code j} of step {@code n}: an inline value, a string and a link to the next subject. */
    List<Quad> quads(long n, int j) {
        Node g = graph(j);
        Node s = subject(n, j);
        return List.of(numbered(n, j),
                       Quad.create(g, s, LABEL, NodeFactory.createLiteralString("label " + j)),
                       Quad.create(g, s, NEXT, subject(n, j + 1)));
    }

    private List<Quad> data(long n) {
        List<Quad> data = new ArrayList<>();
        for ( int j = 0; j < size(n); j++ )
            data.addAll(quads(n, j));
        return data;
    }

    private static Quad counter(long n) {
        return Quad.create(Quad.defaultGraphIRI, STATE, STEP, integer(n));
    }

    /** Everything in the dataset once step {@code k} is the last one committed. */
    Set<Quad> expected(long k) {
        Set<Quad> expected = new HashSet<>();
        if ( k == 0 )
            return expected;
        expected.add(counter(k));
        for ( long n = Math.max(1, k - KEPT + 1); n <= k; n++ )
            expected.addAll(data(n));
        return expected;
    }

    /** Make the changes of step {@code n}, in the write transaction of the caller. */
    void apply(DatasetGraph dsg, long n) {
        dsg.delete(counter(n - 1));
        dsg.add(counter(n));
        data(n).forEach(dsg::add);
        if ( n > KEPT )
            data(n - KEPT).forEach(dsg::delete);
    }

    /** The number of the last step that the transaction of the caller can see; 0 for an empty dataset. */
    long step(DatasetGraph dsg) {
        List<Quad> counters = Iter.toList(dsg.find(Quad.defaultGraphIRI, STATE, STEP, Node.ANY));
        assertTrue(counters.size() <= 1, () -> "More than one step recorded: " + counters);
        return counters.isEmpty() ? 0 : ((Number)counters.get(0).getObject().getLiteralValue()).longValue();
    }

    /**
     * Check that the dataset holds exactly the result of the steps up to the one it
     * records, and that all its indexes hold the same tuples. Returns the step.
     */
    long verify(DatasetGraph dsg) {
        long k = step(dsg);
        Set<Quad> expected = expected(k);
        Set<Quad> actual = new HashSet<>();
        dsg.find().forEachRemaining(q -> actual.add(q.isDefaultGraph() ? Quad.create(Quad.defaultGraphIRI, q.asTriple()) : q));
        if ( ! expected.equals(actual) ) {
            Set<Quad> missing = new HashSet<>(expected);
            missing.removeAll(actual);
            Set<Quad> extra = new HashSet<>(actual);
            extra.removeAll(expected);
            throw new AssertionError("Not the state after step " + k + ": " + missing.size() + " quads missing, "
                                     + extra.size() + " not expected; for example " + first(missing) + " and " + first(extra));
        }
        DatasetGraphTDB tdb = (DatasetGraphTDB)dsg;
        long triples = agree(tdb.getTripleTable().getNodeTupleTable().getTupleTable().getIndexes());
        long quads = agree(tdb.getQuadTable().getNodeTupleTable().getTupleTable().getIndexes());
        assertEquals(expected.size(), triples + quads, "tuples in the indexes");
        return k;
    }

    private static Object first(Set<Quad> quads) {
        return quads.isEmpty() ? "none" : quads.iterator().next();
    }

    /** Check that every index holds the same tuples; returns how many. */
    static long agree(TupleIndex[] indexes) {
        Set<Tuple<NodeId>> first = Iter.toSet(indexes[0].all());
        for ( int i = 1; i < indexes.length; i++ )
            assertEquals(first, Iter.toSet(indexes[i].all()),
                         "Index " + indexes[i].getName() + " differs from " + indexes[0].getName());
        return first.size();
    }

    /**
     * Check the state after step {@code k} by lookups: what the query engine does,
     * and so the path through cursors that are kept, followed and replayed.
     */
    void probe(DatasetGraph dsg, long k, Random random) {
        if ( k == 0 )
            return;
        for ( int i = 0; i < 20; i++ ) {
            long n = Math.max(1, k - random.nextInt(KEPT));
            int size = size(n);
            int j = random.nextInt(size);
            List<Quad> quads = quads(n, j);
            Quad any = quads.get(0);
            for ( Quad quad : quads )
                assertTrue(dsg.contains(quad), () -> "Step " + k + " lacks " + quad);
            assertEquals(Set.copyOf(quads), Iter.toSet(dsg.find(any.getGraph(), any.getSubject(), Node.ANY, Node.ANY)),
                         "by subject, at step " + k);
            Quad link = quads.get(2);
            assertTrue(Iter.toSet(dsg.find(link.getGraph(), Node.ANY, NEXT, link.getObject())).contains(link),
                       () -> "by object, at step " + k + ": " + link);
            // A run of lookups in ascending order, some past the end of the step.
            for ( int next = j; next < j + 30; next++ ) {
                Quad quad = numbered(n, next);
                assertEquals(next < size, dsg.contains(quad), () -> "At step " + k + ": " + quad);
            }
        }
        if ( k > KEPT ) {
            long deleted = k - KEPT;
            int j = random.nextInt(size(deleted));
            assertFalse(dsg.contains(numbered(deleted, j)), () -> "Step " + k + " still has data of step " + deleted);
        }
    }
}
