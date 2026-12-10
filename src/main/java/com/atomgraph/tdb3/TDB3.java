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
package com.atomgraph.tdb3;

import org.apache.jena.sys.JenaSystem;
import com.atomgraph.tdb3.assembler.VocabTDB3;

/** Constants and initialization of TDB3. */
public final class TDB3 {
    private TDB3() {}

    /** Namespace of the TDB3 assembler vocabulary and of TDB3 context symbols. */
    public static final String namespace = "https://w3id.org/atomgraph/tdb3#";

    /**
     * Make TDB3 known to Jena: register the dataset assembler. Jena calls this
     * during its own initialization when TDB3 is on the classpath.
     */
    public static void init() {
        JenaSystem.init();
        VocabTDB3.init();
    }
}
