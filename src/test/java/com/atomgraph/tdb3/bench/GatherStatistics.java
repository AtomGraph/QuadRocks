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
package com.atomgraph.tdb3.bench;

import org.apache.jena.dboe.sys.Names;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.solver.stats.Stats;
import org.apache.jena.tdb2.solver.stats.StatsResults;
import org.apache.jena.tdb2.sys.TDBInternal;
import com.atomgraph.tdb3.TDB3Factory;

/**
 * Gives a loaded database the statistics that TDB's optimizer uses to order the
 * patterns of a query, so that TDB2 and TDB3 are compared on the same footing:
 * for TDB3 {@link TDB3Factory#optimize}, for TDB2 the same statistics written
 * where TDB2 looks for them. They take effect when the database is next opened.
 * <p>
 * Usage: {@code GatherStatistics <TDB2|TDB3> <database directory>}
 */
public class GatherStatistics {

    public static void main(String... args) {
        long start = System.nanoTime();
        if ( args[0].equals("TDB3") ) {
            DatasetGraph dsg = TDB3Factory.connectDatasetGraph(args[1]);
            TDB3Factory.optimize(dsg);
            TDB3Factory.release(dsg);
        } else {
            DatasetGraph dsg = DatabaseMgr.connectDatasetGraph(args[1]);
            StatsResults statistics = Txn.calculateRead(dsg, () -> Stats.gather(dsg.getDefaultGraph()).results());
            Stats.write(TDBInternal.getDatasetGraphTDB(dsg).getLocation().getPath(Names.optStats), statistics);
        }
        System.out.printf("%s statistics: %.1f s%n", args[0], (System.nanoTime() - start) / 1e9);
        System.exit(0);
    }
}
