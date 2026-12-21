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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import vectors.Hex;
import vectors.Json;

/** A revision built from a manifest in the test resources (path, flag, content). Revision names resolve only to numbers and to {@code null}. */
final class FixtureRevision implements Filesets.Revision {
    static final FixtureRevision EMPTY = new FixtureRevision(new LinkedHashMap<>(), Map.of(), null, Map.of());

    record Entry(String flag, byte[] data) {}

    private final Map<String, Entry> files;
    private final Map<String, String> copies;
    private final FixtureRevision parent;
    private final Map<String, FixtureRevision> names;

    FixtureRevision(Map<String, Entry> files, Map<String, String> copies, FixtureRevision parent,
        Map<String, FixtureRevision> names) {
        this.files = files;
        this.copies = copies;
        this.parent = parent;
        this.names = names;
    }

    static Map<String, Entry> entries(Object list) {
        Map<String, Entry> out = new LinkedHashMap<>();
        for (Object o : Json.list(list)) {
            Map<String, Object> e = Json.map(o);
            out.put(new String(Hex.decode(Json.str(e.get("path"))), StandardCharsets.ISO_8859_1),
                new Entry(Json.str(e.get("flag")), Hex.decode(Json.str(e.get("data")))));
        }
        return out;
    }

    /** The {@code fileset} repository: revisions 0 and 1. */
    static Map<String, FixtureRevision> filesetRepo(Map<String, Object> fx) {
        Map<String, FixtureRevision> names = new HashMap<>();
        FixtureRevision r0 = new FixtureRevision(entries(fx.get("0")), Map.of(), EMPTY, names);
        Map<String, String> copies = new HashMap<>();
        for (Map.Entry<String, Object> e : Json.map(fx.get("copies1")).entrySet()) {
            copies.put(e.getKey(), Json.str(e.getValue()));
        }
        FixtureRevision r1 = new FixtureRevision(entries(fx.get("1")), copies, r0, names);
        names.put("0", r0);
        names.put("1", r1);
        names.put("null", EMPTY);
        return names;
    }

    /** The {@code patterns} repository: the single revision 0. */
    static FixtureRevision patternsRepo(Object list) {
        Map<String, FixtureRevision> names = new HashMap<>();
        FixtureRevision r0 = new FixtureRevision(entries(list), Map.of(), EMPTY, names);
        names.put("0", r0);
        names.put("null", EMPTY);
        return r0;
    }

    private Entry entry(byte[] path) {
        Entry e = files.get(new String(path, StandardCharsets.ISO_8859_1));
        if (e == null) {
            throw new IllegalArgumentException("없는 파일");
        }
        return e;
    }

    @Override
    public List<byte[]> paths() {
        List<byte[]> out = new ArrayList<>();
        for (String p : files.keySet()) {
            out.add(p.getBytes(StandardCharsets.ISO_8859_1));
        }
        return out;
    }

    @Override
    public String flag(byte[] path) {
        return entry(path).flag();
    }

    @Override
    public long size(byte[] path) {
        return entry(path).data().length;
    }

    @Override
    public InputStream open(byte[] path) {
        return new ByteArrayInputStream(entry(path).data());
    }

    @Override
    public String contentId(byte[] path) throws IOException {
        try {
            return Hex.encode(MessageDigest.getInstance("SHA-1").digest(entry(path).data()));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    @Override
    public byte[] copySource(byte[] path) {
        String s = copies.get(new String(path, StandardCharsets.ISO_8859_1));
        return s == null ? null : s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Override
    public Filesets.Revision parent() {
        return parent == null ? EMPTY : parent;
    }

    @Override
    public Filesets.Revision resolve(String name) {
        FixtureRevision r = names.get(name);
        if (r == null) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
        }
        return r;
    }
}
