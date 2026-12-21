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

import io.github.search5.hg4j.internal.exchange.ClonebundleManifest;
import io.github.search5.hg4j.internal.exchange.RequiredRam;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Chooses a pull bundle: the file of the first line, in file order, of {@code .hg/pullbundles.manifest} that fits the request.
 * The file is sent byte for byte; nothing is built.
 *
 * <p>A field without {@code =} is skipped on its own. A line with a malformed node list, a node the server does not have, or a
 * file that points outside {@code .hg} is skipped, and each skipped line leaves one warning (line number and reason, never a
 * server path).
 *
 * @apiNote A line fits when its {@code BUNDLESPEC} is usable by the client, its {@code REQUIREDRAM} fits the physical memory,
 *     and its {@code heads} and {@code bases} fit the request, see {@link #find}. There is no comment syntax: a line that is not
 *     empty is an entry.
 * @implNote Heads and common nodes are expanded into ancestor bit sets over the changelog, so the cost of one request is
 *     proportional to the number of revisions, once for the common nodes and at most once more for the request heads.
 */
final class PullBundles {
    private static final Set<String> KNOWN_COMPRESSIONS = Set.of("none", "gzip", "bzip2", "zstd");
    private static final Set<String> KNOWN_VERSIONS = Set.of("v1", "v2", "v3");

    private PullBundles() {}

    /** Reports a skipped manifest line to the log consumer and to the line observer. */
    private static void skip(Consumer<String> warn, WireOptions.SkippedLine skippedLine, int line, String reason, String why) {
        warn.accept("pull bundle manifest line " + line + " skipped: " + why);
        skippedLine.skipped(line, reason);
    }

    /**
     * Finds the file of the first manifest line that fits the request.
     *
     * @param s the served view
     * @param hgDir the {@code .hg} directory that holds the manifest and that every file must stay inside
     * @param heads the heads of the request, or {@code null} when none were given
     * @param common the common nodes of the request (only visible nodes the server knows)
     * @param peerCaps the capability words of the peer; the {@code comp=} word lists the compressions it accepts (when it is
     *     absent, all are assumed to be accepted except where {@link #usableSpec} says otherwise)
     * @param warn receives one log line per skipped manifest line
     * @param skippedLine receives the line number and reason of each skipped line
     * @param physicalMemory the physical memory in bytes to compare with {@code REQUIREDRAM}
     * @return the bundle file, or empty when there is no manifest or no line fits
     * @throws IOException if the manifest cannot be read
     * @apiNote A line with {@code heads} fits only if all its heads are in the ancestors of the request heads and common nodes,
     *     and not all of them are already in the ancestors of the common nodes (otherwise the client would learn nothing). A
     *     line with {@code bases} fits only if it has at least one base and every base is an ancestor of the common nodes.
     *     A line with {@code heads} never fits a request without heads. A file that is not a readable regular file is skipped
     *     with the reason {@code missing}.
     */
    static Optional<Path> find(Served s, Path hgDir, List<byte[]> heads, List<byte[]> common, java.util.Collection<String> peerCaps,
            Consumer<String> warn, WireOptions.SkippedLine skippedLine, long physicalMemory) throws IOException {
        byte[] manifest;
        try {
            manifest = Files.readAllBytes(hgDir.resolve("pullbundles.manifest"));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        List<String> comps = null;
        for (String c : peerCaps) {
            if (c.startsWith("comp=")) {
                comps = Arrays.asList(c.substring(5).split(","));
            }
        }
        BitSet commonAnc = ancestors(s, common);
        BitSet requestAnc = null;
        String[] lines = new String(manifest, StandardCharsets.ISO_8859_1).split("\n", -1);
        for (int ln = 0; ln < lines.length; ln++) {
            String line = lines[ln].trim();
            if (line.isEmpty()) { // there is no comment syntax
                continue;
            }
            List<ClonebundleManifest.Entry> parsed = ClonebundleManifest.parse(Served.ascii(line));
            if (parsed.isEmpty()) {
                continue;
            }
            ClonebundleManifest.Entry e = parsed.get(0);
            Path file = confine(hgDir, e.url());
            if (file == null) {
                skip(warn, skippedLine, ln + 1, linkEscape(hgDir, e.url()) ? "symlink-outside" : "outside-hg",
                        "file outside the repository");
                continue;
            }
            Map<String, String> a = e.attributes();
            List<byte[]> lineHeads;
            List<byte[]> lineBases;
            try {
                lineHeads = a.containsKey("heads") ? nodes(a.get("heads")) : null;
                lineBases = a.containsKey("bases") ? nodes(a.get("bases")) : null;
            } catch (BadRequest bad) {
                skip(warn, skippedLine, ln + 1, "malformed", "malformed node list");
                continue;
            }
            boolean unknown = hasUnknown(s, lineHeads) || hasUnknown(s, lineBases);
            if (unknown) {
                skip(warn, skippedLine, ln + 1, "unknown-node", "unknown changeset");
                continue;
            }
            if (!usableSpec(a.get("BUNDLESPEC"), comps) || !RequiredRam.allows(a.get("REQUIREDRAM"), physicalMemory)) {
                continue;
            }
            if (lineHeads != null) {
                if (heads == null) {
                    continue;
                }
                if (requestAnc == null) {
                    List<byte[]> all = new ArrayList<>(heads);
                    all.addAll(common);
                    requestAnc = ancestors(s, all);
                }
                boolean allIn = true;
                boolean allInCommon = true;
                for (byte[] n : lineHeads) {
                    int r = s.isNull(n) ? -1 : s.find(n);
                    allIn &= r >= 0 && requestAnc.get(r);
                    allInCommon &= r >= 0 && commonAnc.get(r);
                }
                if (!allIn || allInCommon) {
                    continue;
                }
            }
            if (lineBases != null) {
                boolean ok = !lineBases.isEmpty();
                for (byte[] n : lineBases) {
                    int r = s.isNull(n) ? -1 : s.find(n);
                    ok &= r >= 0 && commonAnc.get(r);
                }
                if (!ok) {
                    continue;
                }
            }
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) { // directories and unreadable files are skipped too
                skip(warn, skippedLine, ln + 1, "missing", "file is missing");
                continue;
            }
            return Optional.of(file);
        }
        return Optional.empty();
    }

    /** Tells whether the list holds a non-null node that the repository does not have; a {@code null} list has none. */
    private static boolean hasUnknown(Served s, List<byte[]> l) {
        if (l != null) {
            for (byte[] n : l) {
                if (!s.isNull(n) && s.find(n) < 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Parses nodes separated by semicolons; a malformed node throws {@link BadRequest}. */
    private static List<byte[]> nodes(String joined) {
        List<byte[]> out = new ArrayList<>();
        for (String p : joined.split(";", -1)) {
            out.add(Served.node(Served.ascii(p)));
        }
        return out;
    }

    /**
     * Returns the set of revisions that are the given tips or their ancestors; unknown tips are ignored.
     *
     * @implNote A single pass from the highest set revision downwards is enough because parents always have lower numbers.
     */
    private static BitSet ancestors(Served s, List<byte[]> tips) {
        BitSet set = new BitSet(s.cl.count());
        for (byte[] n : tips) {
            int r = s.isNull(n) ? -1 : s.find(n);
            if (r >= 0) {
                set.set(r);
            }
        }
        for (int r = set.length() - 1; r >= 0; r--) {
            if (set.get(r)) {
                int p1 = s.cl.p1(r);
                int p2 = s.cl.p2(r);
                if (p1 >= 0) {
                    set.set(p1);
                }
                if (p2 >= 0) {
                    set.set(p2);
                }
            }
        }
        return set;
    }

    /** Tells whether the name points inside {@code .hg} by its text but leaves it when links are followed (the reason {@code symlink-outside}). */
    private static boolean linkEscape(Path hgDir, String name) throws IOException {
        if (name.isEmpty() || name.indexOf('\0') >= 0 || name.endsWith("/") || Path.of(name).isAbsolute()) {
            return false;
        }
        Path base = hgDir.toRealPath();
        Path p = base.resolve(name).normalize();
        return p.startsWith(base) && !p.equals(base);
    }

    /**
     * Resolves a manifest file name to a path inside {@code hgDir}.
     *
     * @return the path, or {@code null} for an empty name, a name with NUL or a trailing slash, an absolute path, a path that
     *     leaves {@code hgDir} through {@code ..}, or an existing file that leaves it through a link
     * @throws IOException if {@code hgDir} cannot be resolved
     * @apiNote This is a security check: files outside {@code .hg} are never served.
     */
    static Path confine(Path hgDir, String name) throws IOException {
        if (name.isEmpty() || name.indexOf('\0') >= 0 || name.endsWith("/")) {
            return null;
        }
        Path base = hgDir.toRealPath();
        Path p = base.resolve(name).normalize();
        if (Path.of(name).isAbsolute() || !p.startsWith(base) || p.equals(base)) {
            return null;
        }
        if (Files.exists(p)) {
            Path real = p.toRealPath();
            if (!real.startsWith(base)) {
                return null;
            }
        }
        return p;
    }

    /**
     * Tells whether the client can use a {@code BUNDLESPEC}.
     *
     * <p>Not usable are: a spec with {@code stream=v2} as a parameter (only exactly that value), a spec without a
     * {@code <compression>-<version>} head, an unknown compression ({@code none}, {@code gzip}, {@code bzip2}, {@code zstd}) or
     * version ({@code v1}, {@code v2}, {@code v3}), and a compression that the client did not announce in {@code comp=}. Without
     * {@code comp=}, {@code none} and {@code gzip} are accepted; otherwise {@code none} needs {@code none}, {@code gzip} needs
     * {@code zlib}, and the others need their own name.
     *
     * @apiNote Mercurial 7.2 uses {@code none} only when the peer lists {@code none} in {@code comp=} (once {@code comp=} is present); this library does the same.
     *     A missing {@code BUNDLESPEC} is usable.
     */
    private static boolean usableSpec(String spec, List<String> comps) {
        if (spec == null) {
            return true;
        }
        String head = spec.split(";", -1)[0];
        String[] params = spec.split(";", -1);
        for (int i = 1; i < params.length; i++) {
            if (params[i].equals("stream=v2")) { // only exactly this value
                return false;
            }
        }
        int dash = head.indexOf('-');
        if (dash < 0) {
            return false;
        }
        String comp = head.substring(0, dash);
        String version = head.substring(dash + 1);
        if (!KNOWN_COMPRESSIONS.contains(comp) || !KNOWN_VERSIONS.contains(version)) {
            return false;
        }
        return switch (comp) {
            case "none" -> comps == null || comps.contains("none"); // see the apiNote: needs none in comp=
            case "gzip" -> comps == null || comps.contains("zlib");
            default -> comps != null && comps.contains(comp);
        };
    }
}
