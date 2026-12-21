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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.apache.jena.atlas.io.IO;
import org.apache.jena.atlas.logging.FmtLog;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.fuseki.Fuseki;
import org.apache.jena.fuseki.mgt.FusekiServerCtl;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import com.atomgraph.quadrocks.QuadRocksFactory;

/**
 * Removes the database of a QuadRocks dataset that Fuseki's admin operation deletes, as Fuseki does
 * for TDB2.
 * <p>
 * Fuseki 6 deletes the files of a TDB2 database when the dataset has exactly one configuration file
 * in the server's {@code configuration} area (it was added through the admin operation or the UI,
 * from a template or an uploaded configuration) and the files are at {@code databases/NAME} in the
 * server's area and are not a symbolic link. It recognises TDB2 by its database container class,
 * which a QuadRocks dataset is not, so for QuadRocks it removes the configuration and closes the
 * dataset but leaves the files: a dataset created again with the same name would open the old data.
 * <p>
 * This filter, around the admin operation, applies the same rule to a QuadRocks dataset, with one
 * more condition: the dataset's own location must be {@code databases/NAME}. Once Fuseki has
 * answered with success and removed the configuration file, the database is released and its files
 * are deleted. A database that Fuseki did not create (no configuration file of its own, or stored
 * anywhere else) is never deleted.
 */
public class DeleteDatabaseFilter implements Filter {

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        Deletion deletion = null;
        if ( request instanceof HttpServletRequest httpRequest && "DELETE".equals(httpRequest.getMethod()) )
            deletion = deletion(httpRequest);
        chain.doFilter(request, response);
        if ( deletion != null && response instanceof HttpServletResponse httpResponse )
            deletion.complete(httpResponse.getStatus());
    }

    /** A QuadRocks database that Fuseki manages and is about to delete; null if there is none. */
    private static Deletion deletion(HttpServletRequest request) {
        Path databases = FusekiServerCtl.dirDatabases;
        if ( databases == null || FusekiServerCtl.dirConfiguration == null )
            return null;
        // As Fuseki finds the dataset name: the path after the admin operation's own.
        String item = request.getPathInfo();
        if ( item == null )
            return null;
        while ( item.startsWith("//") )
            item = item.substring(1);
        String name = DataAccessPoint.canonical(item);
        String filename = name.startsWith("/") ? name.substring(1) : name;
        if ( filename.isEmpty() )
            return null;

        DataAccessPointRegistry registry = DataAccessPointRegistry.get(request.getServletContext());
        DataAccessPoint accessPoint = registry == null ? null : registry.get(name);
        if ( accessPoint == null || accessPoint.getDataService() == null )
            return null;
        DatasetGraphTDB dataset = quadRocks(accessPoint.getDataService().getDataset());
        if ( dataset == null )
            return null;
        Location location = dataset.getLocation();
        if ( location.isMem() )
            return null;

        List<String> configurations = FusekiServerCtl.existingConfigurationFile(filename);
        if ( configurations.size() != 1 )
            // Not created through the admin operation: Fuseki keeps the database, and so do we.
            return null;
        Path directory = databases.resolve(filename);
        if ( ! sameFile(directory, Path.of(location.getDirectoryPath())) ) {
            FmtLog.info(Fuseki.adminLog, "QuadRocks database of %s is at %s, not in the server's databases area: it is not deleted with the dataset",
                        name, location.getDirectoryPath());
            return null;
        }
        return new Deletion(name, dataset, Path.of(configurations.get(0)), directory);
    }

    private static boolean sameFile(Path path1, Path path2) {
        try {
            return Files.exists(path1) && Files.exists(path2) && Files.isSameFile(path1, path2);
        } catch (IOException ex) {
            return false;
        }
    }

    /** The QuadRocks dataset that {@code dataset} is or wraps, or null. */
    private static DatasetGraphTDB quadRocks(DatasetGraph dataset) {
        DatasetGraph dsg = dataset;
        while ( true ) {
            if ( dsg instanceof DatasetGraphTDB tdb )
                return QuadRocksFactory.isQuadRocks(tdb) ? tdb : null;
            if ( ! (dsg instanceof DatasetGraphWrapper wrapper) )
                return null;
            dsg = wrapper.getWrapped();
        }
    }

    private record Deletion(String name, DatasetGraphTDB dataset, Path configuration, Path directory) {

        void complete(int status) {
            // Fuseki deleted the dataset if it answered with success and removed its configuration.
            if ( status < 200 || status >= 300 || Files.exists(configuration) )
                return;
            // Fuseki has closed the dataset, which releases the database; this makes sure of it.
            dataset.shutdown();
            if ( ! Files.exists(directory) )
                return;
            if ( Files.isSymbolicLink(directory) ) {
                FmtLog.info(Fuseki.adminLog, "QuadRocks database %s is a symbolic link, not removing files", directory);
                return;
            }
            try {
                IO.deleteAll(directory);
                FmtLog.info(Fuseki.adminLog, "Deleted QuadRocks database files %s of %s", directory, name);
            } catch (RuntimeException ex) {
                FmtLog.error(Fuseki.adminLog, ex, "Error while deleting QuadRocks database files %s: %s", directory, ex.getMessage());
            }
        }
    }
}
