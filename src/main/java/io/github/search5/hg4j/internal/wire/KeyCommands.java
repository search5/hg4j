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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import io.github.search5.hg4j.internal.query.Bookmarks;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The {@code listkeys} command: lists the keys of one namespace ({@code namespaces}, {@code bookmarks}, {@code phases}). The
 * {@code LISTKEYS} part of {@code getbundle} uses the same content.
 *
 * @implNote Only changesets that the server shows are listed, and excluded bookmarks are left out. Namespaces unknown to the
 *     server give an empty list.
 */
final class KeyCommands {
    private KeyCommands() {}

    /** Returns the (key, value) pairs of one namespace sorted by key bytes; an unknown namespace gives an empty list. */
    static List<PartPayloads.Key> keys(Served s, byte[] namespace) throws IOException {
        return keys(s, namespace, true);
    }

    /**
     * Returns the pairs of one namespace.
     *
     * @param sorted {@code true} for the byte order of the keys used by {@code listkeys}; {@code false} for the order used in a
     *     bundle part (for the {@code namespaces} namespace this is {@code namespaces}, {@code bookmarks}, {@code phases}; the
     *     sorted order is {@code bookmarks}, {@code namespaces}, {@code phases})
     * @implNote The {@code phases} namespace lists the draft roots as node to {@code 1}, and, when {@code phases.publish} is true,
     *     the entry {@code publishing} to {@code True}. The two are independent in this code: the draft roots come from the stored
     *     phase-roots file whether or not the server is publishing, so a publishing server lists the stored draft roots as well.
     */
    static List<PartPayloads.Key> keys(Served s, byte[] namespace, boolean sorted) throws IOException {
        String ns = new String(namespace, StandardCharsets.ISO_8859_1);
        List<PartPayloads.Key> out = new ArrayList<>();
        switch (ns) {
            case "namespaces" -> {
                for (String k : sorted ? new String[] {"bookmarks", "namespaces", "obsolete", "phases"}
                        : new String[] {"namespaces", "bookmarks", "obsolete", "phases"}) {
                    if (k.equals("obsolete") && !s.evolution) {
                        continue;
                    }
                    out.add(new PartPayloads.Key(Served.ascii(k), new byte[0]));
                }
            }
            case "bookmarks" -> {
                for (Bookmarks.Entry b : s.exchangedBookmarks()) {
                    out.add(new PartPayloads.Key(b.name(), Served.ascii(Served.hex(b.node()))));
                }
            }
            case "phases" -> {
                for (byte[] root : draftRoots(s)) {
                    out.add(new PartPayloads.Key(Served.ascii(Served.hex(root)), Served.ascii("1")));
                }
                if (publishing(s)) {
                    out.add(new PartPayloads.Key(Served.ascii("publishing"), Served.ascii("True")));
                }
            }
            case "obsolete" -> {
                if (s.evolution) {
                    obsolete(s, out);
                }
            }
            default -> { }
        }
        if (sorted) {
            out.sort((a, b) -> Arrays.compareUnsigned(a.key(), b.key()));
        }
        return out;
    }

    /** Largest sum of record bytes in one {@code dump} value (before the version byte). */
    private static final int DUMP_BYTES = 5300;

    /**
     * Fills the {@code obsolete} namespace: every marker the server may show that version 0 can hold, sorted, in groups of at most
     * {@code 5300} record bytes written as {@code dump0}, {@code dump1}, ... in base 85. The group with the largest number holds the
     * records that sort first. A marker version 0 cannot hold is left out (it stays in the store and keeps hiding).
     */
    private static void obsolete(Served s, List<PartPayloads.Key> out) throws IOException {
        List<io.github.search5.hg4j.internal.query.ObsMarker> all = new ArrayList<>();
        io.github.search5.hg4j.internal.query.ObsRelevance.visibleOnly(s.repo.layout().storeDir().resolve("obsstore"), s.cl,
                s.st.phases(), m -> {
                    if (io.github.search5.hg4j.internal.write.ObsMarkerCodec.expressibleV0(m)) {
                        all.add(m);
                    }
                });
        all.sort(KeyCommands::compareMarkers);
        List<List<byte[]>> groups = new ArrayList<>();
        List<byte[]> cur = new ArrayList<>();
        int size = 0;
        for (var m : all) {
            byte[] rec;
            try {
                rec = io.github.search5.hg4j.internal.write.ObsMarkerCodec.encodeV0(m);
            } catch (io.github.search5.hg4j.internal.write.ObsMarkerRefusedException e) {
                continue;
            }
            if (!cur.isEmpty() && size + rec.length > DUMP_BYTES) {
                groups.add(cur);
                cur = new ArrayList<>();
                size = 0;
            }
            cur.add(rec);
            size += rec.length;
        }
        if (!cur.isEmpty()) {
            groups.add(cur);
        }
        int n = groups.size();
        for (int i = 0; i < n; i++) {
            // the last number is the first group in sort order
            List<byte[]> g = groups.get(n - 1 - i);
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            b.write(0);
            g.forEach(b::writeBytes);
            out.add(new PartPayloads.Key(Served.ascii("dump" + i), io.github.search5.hg4j.internal.common.Base85.encode(b.toByteArray())));
        }
    }

    private static int compareMarkers(io.github.search5.hg4j.internal.query.ObsMarker a, io.github.search5.hg4j.internal.query.ObsMarker b) {
        int c = Arrays.compareUnsigned(a.precursor(), b.precursor());
        if (c != 0) {
            return c;
        }
        for (int i = 0; i < Math.min(a.successors().size(), b.successors().size()); i++) {
            c = Arrays.compareUnsigned(a.successors().get(i), b.successors().get(i));
            if (c != 0) {
                return c;
            }
        }
        c = Integer.compare(a.successors().size(), b.successors().size());
        if (c != 0) {
            return c;
        }
        c = Integer.compare(a.flags(), b.flags());
        if (c != 0) {
            return c;
        }
        c = Arrays.compareUnsigned(io.github.search5.hg4j.internal.write.ObsMarkerCodec.metaBytes(a, false),
                io.github.search5.hg4j.internal.write.ObsMarkerCodec.metaBytes(b, false));
        return c != 0 ? c : Double.compare(a.time(), b.time());
    }

    /** Returns the value of {@code phases.publish}, true when unset. */
    static boolean publishing(Served s) throws io.github.search5.hg4j.internal.error.RepoFormatException {
        String v = s.repo.config().get("phases", "publish");
        return v == null || ConfigValues.parseBool("phases", "publish", v);
    }

    /**
     * Returns the nodes of the stored draft lines whose effective phase is draft (hidden ones included, secret ones not), in node
     * order. Redundant lines (a parent that is draft, or the same line twice) are listed as stored, as Mercurial does.
     */
    private static List<byte[]> draftRoots(Served s) throws IOException {
        return s.st.storedDraftRoots();
    }

    /**
     * Lists the keys of a namespace with the hooks around it.
     *
     * <p>The {@code prelistkeys} hook may reject the request; after the keys are computed, the {@code listkeys} hook receives the
     * values that go to the client (excluded names already removed) as {@code HG_VALUES}.
     *
     * @throws HookRefused when {@code prelistkeys} rejects; it carries the hook output
     * @apiNote The failure of the post hook has no effect on the result.
     * @implNote {@code HG_VALUES} is a large text holding every entry, so it is built only when a {@code listkeys} hook is
     *     configured.
     */
    static List<PartPayloads.Key> keysWithHooks(Served s, byte[] namespace, boolean sorted,
            io.github.search5.hg4j.internal.hooks.HookRunner runner) throws IOException {
        return keysWithHooks(s, namespace, sorted, runner, new BoundedOutput());
    }

    /** Same as above, collecting the hook output in {@code sink}; for SSH it is the text sent on the error channel. */
    static List<PartPayloads.Key> keysWithHooks(Served s, byte[] namespace, boolean sorted,
            io.github.search5.hg4j.internal.hooks.HookRunner runner, java.io.ByteArrayOutputStream sink) throws IOException {
        String ns = new String(namespace, StandardCharsets.ISO_8859_1);
        io.github.search5.hg4j.internal.hooks.HookResult pre = runner.run("prelistkeys", java.util.Map.of("HG_NAMESPACE", ns), null, sink);
        if (pre.rejected()) {
            throw new HookRefused(String.valueOf(pre.message()), sink);
        }
        List<PartPayloads.Key> keys = keys(s, namespace, sorted);
        // HG_VALUES is a large text with every entry, so build it only when a listkeys hook exists
        if (!io.github.search5.hg4j.internal.hooks.HookDefinitions.forType(s.st.repo().config().toConfigSet(), "listkeys").isEmpty()) {
            java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
            for (PartPayloads.Key k : keys) {
                values.put(new String(k.key(), StandardCharsets.ISO_8859_1), new String(k.value(), StandardCharsets.ISO_8859_1));
            }
            runner.run("listkeys", java.util.Map.of("HG_NAMESPACE", ns, "HG_VALUES",
                    io.github.search5.hg4j.internal.hooks.HookValues.listkeys(values, n -> false)), null, sink);
        }
        return keys;
    }

    /** Returns the {@code listkeys} text: lines {@code key<TAB>value} joined by a line feed, without a trailing line feed. Hooks run as in {@link #keysWithHooks}. */
    static byte[] listkeys(Served s, byte[] namespace, io.github.search5.hg4j.internal.hooks.HookRunner runner) throws IOException {
        return listkeys(s, namespace, runner, new BoundedOutput());
    }

    /** Same as above, collecting the hook output in {@code sink}. */
    static byte[] listkeys(Served s, byte[] namespace, io.github.search5.hg4j.internal.hooks.HookRunner runner, java.io.ByteArrayOutputStream sink)
            throws IOException {
        return PartPayloads.encodeKeys(keysWithHooks(s, namespace, true, runner, sink));
    }
}
