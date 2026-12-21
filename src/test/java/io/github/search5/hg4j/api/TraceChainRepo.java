/*
 * Copyright 2026 Andrew Lee
 *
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
 */
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.write.TraceChainStore;
import java.nio.file.Path;
import java.util.Map;

/** Repository for the rename chain tests (see {@link TraceChainStore} for how it is built). */
final class TraceChainRepo {
    private TraceChainRepo() {}

    static String name(int k) {
        return TraceChainStore.name(k);
    }

    static int renames(int n, int every) {
        return TraceChainStore.renames(n, every);
    }

    static Path build(Path root, int n, int every) throws Exception {
        return TraceChainStore.build(root, n, every);
    }

    static HgEnvironment env() {
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
    }
}
