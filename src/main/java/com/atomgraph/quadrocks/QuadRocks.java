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

import org.apache.jena.sys.JenaSystem;
import com.atomgraph.quadrocks.assembler.VocabQuadRocks;

/** Constants and initialization of QuadRocks. */
public final class QuadRocks {
    private QuadRocks() {}

    /** Namespace of the QuadRocks assembler vocabulary and of QuadRocks context symbols. */
    public static final String namespace = "https://w3id.org/atomgraph/quadrocks#";

    /**
     * Make QuadRocks known to Jena: register the dataset assembler. Jena calls this
     * during its own initialization when QuadRocks is on the classpath.
     */
    public static void init() {
        JenaSystem.init();
        VocabQuadRocks.init();
    }
}
