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
package io.github.search5.hg4j.internal.lfs;

import java.util.List;
import java.util.Map;
import vectors.Vectors;

/** Reads S09 {@code local.json.xz} (group names: pointers, tracks, reads, ssh). */
final class S09Vectors {
    private S09Vectors() {}

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> local(String group) throws Exception {
        return (List<Map<String, Object>>) ((Map<String, Object>) Vectors.json("S09", "local.json.xz")).get(group);
    }
}
