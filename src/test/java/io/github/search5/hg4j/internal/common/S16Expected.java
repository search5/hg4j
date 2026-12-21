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
package io.github.search5.hg4j.internal.common;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import vectors.Json;
import vectors.Vectors;

/** Test helper that reads S16 expected.json.xz once and caches it. */
final class S16Expected {
    private static Map<String, Object> root;

    private S16Expected() {}

    static synchronized Map<String, Object> root() throws IOException {
        if (root == null) {
            root = Json.map(Vectors.json("S16", "expected.json.xz"));
        }
        return root;
    }

    static List<Object> list(String name) throws IOException {
        return Json.list(root().get(name));
    }

    static Map<String, Object> map(String name) throws IOException {
        return Json.map(root().get(name));
    }
}
