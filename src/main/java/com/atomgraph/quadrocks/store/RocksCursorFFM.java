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

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import com.atomgraph.quadrocks.QuadRocksException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A cursor that steps and reads keys by calling the RocksDB C API through the
 * foreign function interface.
 * <p>
 * A scan makes three native calls for each entry. Through the RocksDB Java API
 * these cost about 100ns together, a third of it for copying the key out with
 * JNI; made this way they cost about 65ns, nearly all of it RocksDB's own work.
 * <p>
 * The C API functions are in the same native library as the Java API, and take a
 * {@code rocksdb_iterator_t*}: a struct whose one field is the C++ iterator that
 * a {@link RocksIterator} holds the address of. This class depends on that layout,
 * which is not a public interface of RocksDB. It is not used if the C API can not
 * be found, or if the system property {@value #PROPERTY} is {@code jni}.
 */
final class RocksCursorFFM extends RocksCursor {

    static final String PROPERTY = "quadrocks.cursor";

    private static final Logger LOG = LoggerFactory.getLogger(RocksCursorFFM.class);

    /** An address that can be read from as a key of any length. */
    private static final AddressLayout KEY_ADDRESS =
        ADDRESS.withTargetLayout(MemoryLayout.sequenceLayout(Integer.MAX_VALUE, JAVA_BYTE));

    private static final MethodHandle VALID, NEXT, KEY;
    static final boolean AVAILABLE;

    static {
        MethodHandle valid = null, next = null, key = null;
        if ( ! "jni".equals(System.getProperty(PROPERTY)) ) {
            try {
                RocksDB.loadLibrary();
                // The library was loaded by the class loader of the RocksDB Java API.
                // If that is not also the class loader of this class, the lookup fails.
                SymbolLookup lookup = SymbolLookup.loaderLookup();
                Linker linker = Linker.nativeLinker();
                // "critical": the call is too short to be worth a thread state transition.
                Linker.Option critical = Linker.Option.critical(false);
                valid = linker.downcallHandle(lookup.findOrThrow("rocksdb_iter_valid"),
                                              FunctionDescriptor.of(JAVA_BYTE, ADDRESS), critical);
                key = linker.downcallHandle(lookup.findOrThrow("rocksdb_iter_key"),
                                            FunctionDescriptor.of(KEY_ADDRESS, ADDRESS, ADDRESS), critical);
                // Not critical: moving on can read from disk.
                next = linker.downcallHandle(lookup.findOrThrow("rocksdb_iter_next"),
                                             FunctionDescriptor.ofVoid(ADDRESS));
            } catch (Throwable ex) {
                LOG.info("RocksDB C API not usable, using the Java API for scans: {}", ex.toString());
                valid = next = key = null;
            }
        }
        VALID = valid;
        NEXT = next;
        KEY = key;
        AVAILABLE = ( next != null );
    }

    /** The {@code rocksdb_iterator_t}: the address of the C++ iterator. */
    private final MemorySegment handle;
    /** Receives the length of a key. */
    private final MemorySegment keyLength;

    RocksCursorFFM(RocksIterator iterator) {
        super(iterator);
        // Freed by the garbage collector: a cursor moves between threads with its transaction.
        Arena arena = Arena.ofAuto();
        this.handle = arena.allocateFrom(JAVA_LONG, iterator.getNativeHandle());
        this.keyLength = arena.allocate(JAVA_LONG);
    }

    @Override
    protected boolean atEntry() {
        try {
            return (byte)VALID.invokeExact(handle) != 0;
        } catch (Throwable ex) { throw failure(ex); }
    }

    @Override
    protected void step() {
        try {
            NEXT.invokeExact(handle);
        } catch (Throwable ex) { throw failure(ex); }
    }

    @Override
    protected int readKey(byte[] bytes) {
        try {
            MemorySegment key = (MemorySegment)KEY.invokeExact(handle, keyLength);
            int length = Math.toIntExact(keyLength.get(JAVA_LONG, 0));
            MemorySegment.copy(key, JAVA_BYTE, 0, bytes, 0, Math.min(length, bytes.length));
            return length;
        } catch (Throwable ex) { throw failure(ex); }
    }

    private static RuntimeException failure(Throwable ex) {
        if ( ex instanceof RuntimeException runtime )
            return runtime;
        if ( ex instanceof Error error )
            throw error;
        return new QuadRocksException("Call to RocksDB failed", ex);
    }
}
