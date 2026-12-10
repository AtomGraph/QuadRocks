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
package com.atomgraph.tdb3.sys;

import org.apache.jena.sys.JenaSubsystemLifecycle;
import com.atomgraph.tdb3.assembler.VocabTDB3;

/** Initializes TDB3 as part of Jena system initialization; found through the service loader. */
public class InitTDB3 implements JenaSubsystemLifecycle {

    @Override
    public void start() {
        VocabTDB3.init();
    }

    @Override
    public void stop() {}

    /** After TDB2 (42), whose classes TDB3 uses. */
    @Override
    public int level() {
        return 45;
    }
}
