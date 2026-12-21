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
package io.github.search5.hg4j.internal.exchange;

import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The part kinds this library knows and the parameter keys each one knows.
 *
 * <p>The reader uses it to refuse unknown mandatory parts and unknown mandatory parameters; an unknown advisory one is ignored.
 */
final class PartCatalog {
    private static final Set<String> NONE = Set.of();
    private static final Map<String, Set<String>> KNOWN = Map.ofEntries(
            Map.entry("changegroup", Set.of("version", "treemanifest", "nbchanges", "targetphase", "delta-compression")),
            Map.entry("stream2", Set.of("bytecount", "filecount", "requirements")),
            Map.entry("replycaps", NONE),
            Map.entry("pushvars", NONE), // Mercurial 7.2: any mandatory parameter is an unknown feature ("pushvars - key"); advisory parameters accept any key.
            Map.entry("check:heads", NONE),
            Map.entry("check:updated-heads", NONE),
            Map.entry("check:bookmarks", NONE),
            Map.entry("check:phases", NONE),
            Map.entry("phase-heads", NONE),
            Map.entry("bookmarks", NONE),
            Map.entry("listkeys", Set.of("namespace")),
            Map.entry("pushkey", Set.of("namespace", "key", "old", "new")),
            Map.entry("obsmarkers", NONE),
            Map.entry("hgtagsfnodes", NONE),
            Map.entry("cache:rev-branch-cache", NONE),
            Map.entry("output", Set.of("in-reply-to")),
            Map.entry("reply:changegroup", Set.of("in-reply-to", "return")),
            Map.entry("reply:obsmarkers", Set.of("in-reply-to", "new")),
            Map.entry("reply:pushkey", Set.of("in-reply-to", "return")),
            Map.entry("error:abort", Set.of("message", "hint")),
            Map.entry("error:pushraced", Set.of("message")),
            Map.entry("error:unsupportedcontent", Set.of("parttype", "params")),
            Map.entry("error:pushkey", Set.of("in-reply-to", "namespace", "key", "new", "old", "ret")),
            Map.entry("remote-changegroup", Set.of("url", "size", "digests", "digest:*")));

    private PartCatalog() {}

    static boolean isKnown(String kind) {
        return KNOWN.containsKey(kind);
    }

    /** Returns whether the part kind knows the parameter key; an unknown kind gives {@code false}. */
    static boolean knowsParam(String kind, String key) {
        @Nullable Set<String> p = KNOWN.get(kind);
        if (p == null) {
            return false;
        }
        if (p.contains("*") || p.contains(key)) {
            return true;
        }
        return kind.equals("remote-changegroup") && key.startsWith("digest:");
    }
}
