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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import vectors.Hex;

/**
 * Canonical forms of S05 wire responses, used for comparison. For bundle2 the canonical form records the part kind
 * (mandatory or advisory), the parameters, the node, parents, linknode and flags of changeset, manifest and file entries, and the contents of other parts. It ignores part order, delta bases,
 * the {@code hgtagsfnodes} and {@code cache:rev-branch-cache} parts, and the caches and nodemap in stream responses. Shared by the wire server tests (S05, and the S06 and S09 serving tests).
 *
 */
public final class WireCanon {
    private WireCanon() {}

    private static boolean dropped(String kind) {
        return kind.equals("hgtagsfnodes") || kind.equals("cache:rev-branch-cache");
    }

    /**
     * Resolves the delta of every revision in a response bundle, recomputes its node, and collects the mismatches as {@code BAD-NODE <node>} (V09).
     * Delta bases are read from the server repository. Censored revisions, LFS revisions (non-zero flags) and stream responses are skipped.
     */
    public static List<String> badNodes(byte[] data, java.nio.file.Path repo) throws IOException {
        byte[] input = data;
        if (data.length < 4 || !new String(data, 0, 4, StandardCharsets.ISO_8859_1).equals("HG20")) {
            input = new byte[data.length + 6];
            System.arraycopy("HG10UN".getBytes(StandardCharsets.ISO_8859_1), 0, input, 0, 6);
            System.arraycopy(data, 0, input, 6, data.length);
        } else {
            for (String l : BundleDumper.dump(new ByteArrayInputStream(data))) {
                if (l.startsWith("part ") && new String(java.util.HexFormat.of().parseHex(l.split(" ")[1]), StandardCharsets.ISO_8859_1)
                        .equalsIgnoreCase("stream2")) {
                    return List.of();
                }
            }
        }
        List<String> bad = new ArrayList<>();
        for (String l : BundleDumper.apply(new ByteArrayInputStream(input), ChangegroupApplyVectorTest.resolverFor(repo))) {
            String[] t = l.trim().split("\\s+");
            if (t[0].equals("rev") && t[t.length - 1].equals("nomatch") && t[2].equals("0")) {
                bad.add("BAD-NODE " + t[1]);
            }
        }
        return bad;
    }

    /** Canonical form of a bundle2, or of a changegroup 01 without a bundle header. */
    public static List<String> bundle(byte[] data) throws IOException {
        if (data.length < 4 || !new String(data, 0, 4, StandardCharsets.ISO_8859_1).equals("HG20")) {
            byte[] withHead = new byte[data.length + 6];
            System.arraycopy("HG10UN".getBytes(StandardCharsets.ISO_8859_1), 0, withHead, 0, 6);
            System.arraycopy(data, 0, withHead, 6, data.length);
            List<String> plain = BundleDumper.dump(new ByteArrayInputStream(withHead));
            List<String[]> segs = new ArrayList<>();
            List<List<String>> revs = new ArrayList<>();
            for (String line : plain.subList(1, plain.size())) {
                String[] t = line.trim().split("\\s+");
                if (t[0].equals("seg")) {
                    segs.add(new String[] {String.join(" ", t)});
                    revs.add(new ArrayList<>());
                } else {
                    revs.get(revs.size() - 1).add(String.join(" ", "rev", t[1], t[2], t[3], t[5], t[6]));
                }
            }
            List<String> out = new ArrayList<>();
            out.add("cg01");
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < segs.size(); i++) {
                order.add(i);
            }
            List<Integer> tail = new ArrayList<>(order.size() > 2 ? order.subList(2, order.size()) : List.of());
            tail.sort((a, b) -> {
                int c = segs.get(a)[0].compareTo(segs.get(b)[0]);
                return c != 0 ? c : cmp(sorted(revs.get(a)), sorted(revs.get(b)));
            });
            List<Integer> fin = new ArrayList<>(order.subList(0, Math.min(2, order.size())));
            fin.addAll(tail);
            for (int i : fin) {
                out.add(segs.get(i)[0]);
                out.addAll(sorted(revs.get(i)));
            }
            return out;
        }
        List<String> plain = BundleDumper.dump(new ByteArrayInputStream(data));
        List<String> out = new ArrayList<>();
        for (String l : plain) {
            if (l.startsWith("container") || l.startsWith("sparam")) {
                out.add(l);
            }
        }
        List<List<String>> parts = new ArrayList<>();
        for (List<String> block : blocks(plain)) {
            List<String> c = canonPart(block);
            if (c != null) {
                parts.add(c);
            }
        }
        parts.sort(WireCanon::cmp);
        for (List<String> p : parts) {
            out.addAll(p);
        }
        return out;
    }

    private static List<List<String>> blocks(List<String> lines) {
        List<List<String>> out = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith("part ") || line.startsWith("interrupt ")) {
                List<String> b = new ArrayList<>();
                b.add(line);
                out.add(b);
            } else if (!out.isEmpty()) {
                out.get(out.size() - 1).add(line);
            }
        }
        return out;
    }

    private static List<String> sorted(List<String> l) {
        List<String> c = new ArrayList<>(l);
        c.sort(null);
        return c;
    }

    private static int cmp(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).compareTo(b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    private static List<String> canonPart(List<String> block) {
        String[] head = block.get(0).split("\\s+");
        String kind = new String(HexFormat.of().parseHex(head[1]), StandardCharsets.ISO_8859_1).toLowerCase(java.util.Locale.ROOT);
        if (dropped(kind)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        out.add("part " + kind + " " + head[3]);
        List<String> params = new ArrayList<>();
        List<String> segNames = new ArrayList<>();
        List<List<String>> segRevs = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (String line : block.subList(1, block.size())) {
            String[] t = line.trim().split("\\s+");
            switch (t[0]) {
                case "param" -> {
                    String key = new String(HexFormat.of().parseHex(t[2]), StandardCharsets.ISO_8859_1);
                    if (kind.equals("stream2") && (key.equals("bytecount") || key.equals("filecount"))) {
                        continue;
                    }
                    params.add(String.join(" ", t[0], t[1], t[2], t.length > 3 ? t[3] : ""));
                }
                case "payload" -> {
                    if (!kind.equals("changegroup") && !kind.equals("stream2")) {
                        rest.add(line.trim());
                    }
                }
                case "seg" -> {
                    segNames.add(String.join(" ", t));
                    segRevs.add(new ArrayList<>());
                }
                case "rev" -> segRevs.get(segRevs.size() - 1).add(String.join(" ", "rev", t[1], t[2], t[3], t[5], t[6]));
                case "entry" -> {
                    byte[] name = HexFormat.of().parseHex(t[2]);
                    String n = new String(name, StandardCharsets.ISO_8859_1);
                    if (t[1].equals("c") || n.endsWith(".n") || n.endsWith(".nd")) {
                        continue;
                    }
                    rest.add(line.trim());
                }
                default -> rest.add(line.trim());
            }
        }
        params.sort(null);
        out.addAll(params);
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < segNames.size(); i++) {
            idx.add(i);
        }
        idx.sort((a, b) -> {
            int c = segNames.get(a).compareTo(segNames.get(b));
            return c != 0 ? c : cmp(sorted(segRevs.get(a)), sorted(segRevs.get(b)));
        });
        for (int i : idx) {
            out.add(segNames.get(i));
            out.addAll(sorted(segRevs.get(i)));
        }
        out.addAll(kind.equals("stream2") ? sorted(rest) : rest);
        return out;
    }

    /** Canonical form of a {@code stream_out} response: the text as is if the status line is not {@code 0}, otherwise the set of entries. */
    public static List<String> streamOut(byte[] data) throws IOException {
        if (data.length < 2 || data[0] != '0' || data[1] != '\n') {
            return List.of(new String(data, StandardCharsets.ISO_8859_1));
        }
        int[] pos = {2};
        String[] head = line(data, pos).split(" ");
        List<String> entries = new ArrayList<>();
        int count = Integer.parseInt(head[0]);
        try {
            for (int i = 0; i < count; i++) {
                String l = line(data, pos);
                int nul = l.indexOf('\0');
                String name = l.substring(0, nul);
                int size = Integer.parseInt(l.substring(nul + 1));
                if (!(name.endsWith(".n") || name.endsWith(".nd"))) {
                    MessageDigest md = MessageDigest.getInstance("SHA-1");
                    md.update(data, pos[0], size);
                    entries.add("entry s " + Hex.encode(name.getBytes(StandardCharsets.ISO_8859_1)) + " " + size + " "
                            + Hex.encode(md.digest()));
                }
                pos[0] += size;
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        entries.sort(null);
        List<String> out = new ArrayList<>();
        out.add("stream_out");
        out.addAll(entries);
        return out;
    }

    private static String line(byte[] d, int[] pos) throws IOException {
        int s = pos[0];
        while (pos[0] < d.length && d[pos[0]] != '\n') {
            pos[0]++;
        }
        if (pos[0] >= d.length) {
            throw new IOException("truncated stream_out");
        }
        String r = new String(d, s, pos[0] - s, StandardCharsets.ISO_8859_1);
        pos[0]++;
        return r;
    }
}
