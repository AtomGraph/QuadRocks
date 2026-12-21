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

package com.atomgraph.quadrocks.fuseki;

import static org.apache.jena.fuseki.Fuseki.serverFunctionPath;

import java.util.Set;

import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiAutoModule;
import org.apache.jena.rdf.model.Model;

/**
 * Fuseki module of QuadRocks, found by Fuseki through {@link java.util.ServiceLoader} when the
 * QuadRocks jar is on the classpath of a Fuseki server.
 * <p>
 * When Fuseki's admin operation deletes a dataset ({@code DELETE /$/datasets/NAME}), Fuseki removes
 * the files of a TDB2 database that it created itself (one with a configuration file in its
 * {@code configuration} area, stored in its {@code databases} area under the dataset's name). It
 * recognises TDB2 by a class that QuadRocks datasets can not be, so this module does the same for a
 * QuadRocks database: see {@link DeleteDatabaseFilter}.
 */
public class FMod_QuadRocks implements FusekiAutoModule {

    @Override
    public String name() {
        return "QuadRocks";
    }

    @Override
    public void prepare(FusekiServer.Builder builder, Set<String> datasetNames, Model configModel) {
        builder.addFilter(serverFunctionPath("/datasets/*"), new DeleteDatabaseFilter());
    }
}
