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
package io.github.search5.hg4j.internal.txn;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Tool that builds folders from the S02 reference states (relative path to content hash, null for a lock link of a dead owner) and compares them. */
final class StateRepos {
    private StateRepos() {}

    static Path blobs() throws IOException {
        return RepoBundle.of(Vectors.file("S02", "blobs.tar.xz")).master();
    }

    static byte[] blob(String hash) throws IOException {
        return Files.readAllBytes(blobs().resolve(hash));
    }

    static long deadPid() throws IOException, InterruptedException {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        return p.pid();
    }

    static String staleOwner() throws IOException, InterruptedException {
        String m = RepoLock.selfOwner();
        return m.substring(0, m.lastIndexOf(':') + 1) + deadPid();
    }

    /** A new repository folder (the root) with the state written under {@code .hg}. */
    static Path make(Map<String, Object> state, String lockOwner) throws IOException {
        Path root = SafeFiles.newTempDir("st");
        Files.createDirectories(root.resolve(".hg/store"));
        for (Map.Entry<String, Object> e : state.entrySet()) {
            Path p = root.resolve(".hg").resolve(e.getKey());
            Files.createDirectories(p.getParent());
            if (e.getValue() == null) {
                Files.createSymbolicLink(p, Path.of(lockOwner));
            } else {
                Files.write(p, blob((String) e.getValue()));
            }
        }
        return root;
    }

    static List<String> files(Path root) throws IOException {
        Path hg = root.resolve(".hg");
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.isEmpty() || rel.equals("cache") || rel.startsWith("cache/") || rel.equals("wcache")
                        || rel.startsWith("wcache/")) {
                    continue;
                }
                if (Files.isSymbolicLink(p) || Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.add(rel);
                }
            }
        }
        out.sort(null);
        return out;
    }

    static boolean isStore(String rel) {
        if (rel.equals("branch") || rel.equals("dirstate") || rel.equals("last-message.txt")) {
            return false;
        }
        String base = rel.substring(rel.lastIndexOf('/') + 1);
        for (String x : new String[] {"journal", "undo", "last-message", "~", ".pending", "lock"}) {
            if (base.contains(x)) {
                return false;
            }
        }
        return !(base.startsWith("tmp") || base.endsWith(".i.a") || base.endsWith(".i.s")
                || rel.startsWith("store/data-s/") || rel.startsWith("store/meta-s/") || rel.startsWith("store/dh/s/")
                || rel.equals("hgrc"));
    }

    private static byte[] sortedLines(byte[] data) {
        List<String> lines = new ArrayList<>();
        int s = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\n') {
                lines.add(new String(data, s, i + 1 - s, java.nio.charset.StandardCharsets.ISO_8859_1));
                s = i + 1;
            }
        }
        if (s < data.length) {
            lines.add(new String(data, s, data.length - s, java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        lines.sort(null);
        return String.join("", lines).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Contents of files a rollback is responsible for (an empty file counts as absent, fncache line order is ignored). Values are ISO-8859-1 text rather than hex. */
    static Map<String, String> contents(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        for (String rel : files(root)) {
            if (!isStore(rel)) {
                continue;
            }
            byte[] d = Files.readAllBytes(root.resolve(".hg").resolve(rel));
            if (rel.equals("store/fncache")) {
                d = sortedLines(d);
            }
            if (d.length > 0) {
                out.put(rel, new String(d, java.nio.charset.StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    static Map<String, String> stateContents(Map<String, Object> state) throws IOException {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : state.entrySet()) {
            if (e.getValue() == null || !isStore(e.getKey())) {
                continue;
            }
            byte[] d = blob((String) e.getValue());
            if (e.getKey().equals("store/fncache")) {
                d = sortedLines(d);
            }
            if (d.length > 0) {
                out.put(e.getKey(), new String(d, java.nio.charset.StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    static List<String> diff(Map<String, String> a, Map<String, String> b) {
        List<String> out = new ArrayList<>();
        java.util.Set<String> keys = new java.util.TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String k : keys) {
            if (!java.util.Objects.equals(a.get(k), b.get(k))) {
                out.add(k);
            }
        }
        return out.size() > 6 ? out.subList(0, 6) : out;
    }

    /** Changelog node list read from only the complete index entries (null if there is none). */
    static List<String> changelogNodes(Path root) throws IOException {
        Path p = root.resolve(".hg/store/00changelog.i");
        if (!Files.exists(p)) {
            return null;
        }
        byte[] raw = Files.readAllBytes(p);
        List<String> out = new ArrayList<>();
        for (int o = 0; o + 64 <= raw.length; o += 64) {
            StringBuilder sb = new StringBuilder();
            for (int i = 32; i < 52; i++) {
                sb.append(String.format("%02x", raw[o + i] & 0xff));
            }
            out.add(sb.toString());
        }
        return out;
    }

    static List<Map<String, Object>> records() throws IOException {
        return Vectors.jsonl("S02", "states.jsonl.xz");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return (List<Object>) o;
    }
}
