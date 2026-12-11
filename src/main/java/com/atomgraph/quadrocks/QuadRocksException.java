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

package com.atomgraph.quadrocks;

import org.apache.jena.tdb2.TDBException;
import org.rocksdb.RocksDBException;

/** A failure in QuadRocks or in the underlying RocksDB database. */
public class QuadRocksException extends TDBException {
    public QuadRocksException(String msg)                { super(msg); }
    public QuadRocksException(String msg, Throwable th)  { super(msg, th); }

    /** Convert a checked RocksDB failure into a {@code QuadRocksException}. */
    public static QuadRocksException wrap(RocksDBException ex) {
        return new QuadRocksException("RocksDB: " + ex.getMessage(), ex);
    }
}
