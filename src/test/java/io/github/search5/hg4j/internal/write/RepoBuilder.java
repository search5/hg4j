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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import vectors.SafeFiles;

/** Test helper: creates an empty repository with a real {@code hg init}, then adds commits (file revisions, manifest, changeset) to it through {@link StoreWriter}. Path keys are byte strings written as ISO-8859-1 text, one character per byte. */
final class RepoBuilder {
    final Path root;
    /** Rewrites each serialized changeset text before it is stored, to produce read inputs the write encoder cannot; null leaves the text unchanged. */
    java.util.function.UnaryOperator<byte[]> changesetPatch;
    /** Per-path revision flags; a non-zero value stores the text as given and sets the flags on the revision (for example LFS pointer revisions). Defaults to 0 for every path. */
    java.util.function.ToIntFunction<String> fileFlags = p -> 0;
    private final TreeMap<String, String> manifestNodes = new TreeMap<>();
    private final TreeMap<String, Integer> fileRevs = new TreeMap<>();
    private int prevFileRevOf(String p) {
        return fileRevs.getOrDefault(p, -1);
    }

    RepoBuilder(String... initArgs) throws Exception {
        root = SafeFiles.newTempDir("wr");
        List<String> a = new ArrayList<>(List.of("init"));
        a.addAll(List.of(initArgs));
        a.add(root.toString());
        TestHg.Out o = TestHg.run(root.getParent(), a.toArray(String[]::new));
        if (o.rc() != 0) {
            throw new IllegalStateException(o.out());
        }
    }

    private TreeMap<String, String> savedManifest = new TreeMap<>();
    private TreeMap<String, Integer> savedRevs = new TreeMap<>();

    void saveState() {
        savedManifest = new TreeMap<>(manifestNodes);
        savedRevs = new TreeMap<>(fileRevs);
    }

    void restoreState() {
        manifestNodes.clear();
        manifestNodes.putAll(savedManifest);
        fileRevs.clear();
        fileRevs.putAll(savedRevs);
    }

    RepoLayout layout() throws IOException {
        return RepoLayout.open(root);
    }

    /** Writes one commit in a single transaction (linkrev is the current changelog revision count) and returns the revision number of the new changeset. */
    int commit(Map<String, byte[]> changed, int p1, int p2, long time) throws Exception {
        try (Transaction tx = Transaction.open(layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            int rev = commitIn(sw, changed, p1, p2, time);
            tx.commit();
            return rev;
        }
    }

    int commitIn(StoreWriter sw, Map<String, byte[]> changed, int p1, int p2, long time) throws Exception {
        return commitIn(sw, changed, p1, p2, time, "tester <t@example.org>".getBytes(StandardCharsets.UTF_8), null, List.of());
    }

    /** Writes a commit whose user, description and extras are given as raw bytes; a null description becomes {@code "commit N"}. */
    int commitRaw(Map<String, byte[]> changed, int p1, int p2, long time, byte[] user, byte[] description, List<ExtraEntry> extras) throws Exception {
        try (Transaction tx = Transaction.open(layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            int rev = commitIn(sw, changed, p1, p2, time, user, description, extras);
            tx.commit();
            return rev;
        }
    }

    int commitIn(StoreWriter sw, Map<String, byte[]> changed, int p1, int p2, long time, byte[] user, byte[] description,
            List<ExtraEntry> extras) throws Exception {
        int link = sw.count("00changelog.i");
        List<byte[]> files = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : new TreeMap<>(changed).entrySet()) {
            String idx = "data/" + e.getKey() + ".i";
            byte[] text = FilelogText.build(List.of(), e.getValue());
            int fp1 = prevFileRevOf(e.getKey());
            int flags = fileFlags.applyAsInt(e.getKey());
            byte[] node;
            if (flags == 0) {
                node = sw.addRevision(idx, text, fp1, -1, link);
            } else {
                try {
                    node = java.security.MessageDigest.getInstance("SHA-1").digest((e.getKey() + "@" + link).getBytes(StandardCharsets.UTF_8));
                } catch (java.security.NoSuchAlgorithmException x) {
                    throw new IllegalStateException(x);
                }
                sw.addReceived(idx, node, text, fp1, -1, link, flags);
            }
            fileRevs.put(e.getKey(), sw.find(idx, node));
            manifestNodes.put(e.getKey(), HexFormat.of().formatHex(node));
            files.add(e.getKey().getBytes(StandardCharsets.ISO_8859_1));
        }
        List<ManifestEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String> e : manifestNodes.entrySet()) {
            entries.add(new ManifestEntry(e.getKey().getBytes(StandardCharsets.ISO_8859_1), e.getValue(), ""));
        }
        byte[] mtext = ManifestCodec.serialize(entries);
        int mcount = sw.count("00manifest.i");
        byte[] mnode = sw.addRevision("00manifest.i", mtext, mcount - 1, -1, link);
        ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), user,
                time, 0, extras, files, description != null ? description : ("commit " + link).getBytes(StandardCharsets.UTF_8));
        byte[] csText = ChangesetCodec.serialize(cd);
        sw.addRevision("00changelog.i", changesetPatch == null ? csText : changesetPatch.apply(csText), p1, p2, link);
        return link;
    }

    /** Writes a commit that streams one large file from {@code content}; the file content is also the stored text. */
    int commitBigFile(String path, Path content, long length, int p1, long time) throws Exception {
        try (Transaction tx = Transaction.open(layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            int link = sw.count("00changelog.i");
            String idx = "data/" + path + ".i";
            byte[] node = sw.addRevisionFromFile(idx, content, length, prevFileRevOf(path), -1, link);
            fileRevs.put(path, sw.find(idx, node));
            manifestNodes.put(path, HexFormat.of().formatHex(node));
            List<ManifestEntry> entries = new ArrayList<>();
            for (Map.Entry<String, String> e : manifestNodes.entrySet()) {
                entries.add(new ManifestEntry(e.getKey().getBytes(StandardCharsets.ISO_8859_1), e.getValue(), ""));
            }
            byte[] mnode = sw.addRevision("00manifest.i", ManifestCodec.serialize(entries), sw.count("00manifest.i") - 1, -1, link);
            ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "tester <t@example.org>".getBytes(StandardCharsets.UTF_8),
                    time, 0, List.<ExtraEntry>of(), List.of(path.getBytes(StandardCharsets.ISO_8859_1)), "big".getBytes(StandardCharsets.UTF_8));
            sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), p1, -1, link);
            tx.commit();
            return link;
        }
    }

    TestHg.Out hg(String... args) throws Exception {
        return TestHg.run(root, args);
    }

    Path hgDir() {
        return root.resolve(".hg");
    }

    static byte[] lines(int n, int seed) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("line ").append(i).append(" seed ").append((i * 31 + seed) % 7).append(" some text to compress\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    void cleanup() throws IOException {
        SafeFiles.deleteTree(root);
    }

    static boolean exists(Path p) {
        return Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }
}
