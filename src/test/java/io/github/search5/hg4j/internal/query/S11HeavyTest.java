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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.DiffText;
import vectors.Vectors;

/** Large inputs under JVM {@code -Xmx256m}: streaming a 384 MiB file, and diffs with huge lines and huge hunks. Heap use must not grow with the file size. */
@Tag("heavy")
class S11HeavyTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void catStreamOf384MiBFile() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        long[] n = new long[1];
        OutputStream sink = new OutputStream() {
            @Override
            public void write(int b) {
                sha.update((byte) b);
                n[0]++;
            }

            @Override
            public void write(byte[] b, int off, int len) {
                sha.update(b, off, len);
                n[0] += len;
            }
        };
        int rev = q.resolve("70632a66cf1557da9d985a44f144a8f3d8297c0c").rev();
        q.cat(rev, "huge.txt".getBytes(StandardCharsets.UTF_8), sink);
        assertThat(n[0]).isEqualTo(402653184L);
        assertThat(HEX.formatHex(sha.digest())).isEqualTo("81f877341fab33cdcff51867a4a67326f49bbe69");
        assertThat(q.size(rev, "huge.txt".getBytes(StandardCharsets.UTF_8))).isEqualTo(402653184L);
    }

    @Test
    void stressDiffsFromTheVectors() throws Exception {
        Path repo = Vectors.bundle("S11", "diff-repos.tar.xz").master().resolve("dfstress");
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        int checked = 0;
        for (Map<String, Object> row : Vectors.jsonl("S11", "diff-expected.jsonl.xz")) {
            if (!"dfstress".equals(row.get("repo")) || !"diff".equals(row.get("k"))) {
                continue;
            }
            List<?> a = (List<?>) row.get("a");
            String opts = (String) a.get(2);
            if (!(opts.equals("n") || opts.equals("g,n") || opts.equals("g") || opts.equals("-")) || !"-".equals(a.get(3))) {
                continue; // this test only looks at rows with default options (S11DiffVectorTest covers all of them)
            }
            boolean git = opts.contains("g");
            boolean nodates = opts.contains("n");
            Differ d = new Differ(q, q.resolve((String) a.get(0)).rev(), q, q.resolve((String) a.get(1)).rev(),
                    Differ.Config.of(git, nodates, opts.contains("a"), UnifiedDiff.Options.plain(3)), List.of());
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            ByteArrayOutputStream normalized = new ByteArrayOutputStream();
            Iterator<Differ.Item> it = d.items();
            long total = 0;
            while (it.hasNext()) {
                byte[] text = it.next().text; // hold the text of one file only
                normalized.write(DiffText.norm(text));
                total += text.length;
            }
            byte[] norm = normalized.toByteArray();
            List<?> want = (List<?>) row.get("x");
            assertThat(HEX.formatHex(md.digest(norm))).as("%s", a).isEqualTo(want.get(1));
            assertThat(total).isGreaterThan(0);
            checked++;
        }
        assertThat(checked).isGreaterThanOrEqualTo(1);
    }

    @Test
    void tgzArchiveOf384MiBFileStreamsWithoutBuffering() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        int rev = q.resolve("70632a66cf1557da9d985a44f144a8f3d8297c0c").rev();
        Path out = vectors.SafeFiles.newTempDir("s11big").resolve("a.tar.gz");
        try {
            try (OutputStream o = java.nio.file.Files.newOutputStream(out)) {
                Archiver.write(q, rev, new Archiver.Request("tgz", "a", List.of(), List.of(), true), o);
            }
            // Stream through the archive, parsing tar headers, to compute the SHA-1 and size of the large member without loading it all into memory
            try (java.io.InputStream in = new java.util.zip.GZIPInputStream(java.nio.file.Files.newInputStream(out), 1 << 16)) {
                boolean seen = false;
                byte[] h = new byte[512];
                byte[] buf = new byte[1 << 16];
                while (in.readNBytes(h, 0, 512) == 512 && h[0] != 0) {
                    long size = Long.parseLong(new String(h, 124, 11, StandardCharsets.US_ASCII).trim(), 8);
                    String name = new String(h, 0, 100, StandardCharsets.UTF_8).trim();
                    MessageDigest md = MessageDigest.getInstance("SHA-1");
                    long left = size;
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        md.update(buf, 0, n);
                        left -= n;
                    }
                    in.skipNBytes((512 - size % 512) % 512);
                    if (name.endsWith("huge.txt")) {
                        assertThat(size).isEqualTo(402653184L);
                        assertThat(HEX.formatHex(md.digest())).isEqualTo("81f877341fab33cdcff51867a4a67326f49bbe69");
                        seen = true;
                    }
                }
                assertThat(seen).isTrue();
            }
        } finally {
            vectors.SafeFiles.deleteTree(out.getParent());
        }
    }

    @Test
    void realHeapExhaustionInOneFileBecomesTooLargeHeapNotAnOutOfMemoryError() throws Exception {
        // DF-33: with limits removed (Config.of sets none), comparing one 384 MiB file as a whole really exhausts the heap under -Xmx256m.
        // No OutOfMemoryError may escape; the file must be reported as "too large" (HEAP), and the JVM must remain usable afterwards
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        int rev = q.resolve("70632a66cf1557da9d985a44f144a8f3d8297c0c").rev();
        Differ.Config base = Differ.Config.of(false, true, false, UnifiedDiff.Options.plain(3));
        Differ.Config unlimited = new Differ.Config(base.git(), base.noDates(), base.allText(), base.text(), null, null, null, null, null,
                null, null, null);
        Differ d = new Differ(q, -1, q, rev, unlimited, List.of());
        Iterator<Differ.Item> it = d.items();
        assertThat(it.hasNext()).isTrue();
        Differ.Item item = it.next();
        assertThat(item.body).isInstanceOfSatisfying(io.github.search5.hg4j.query.DiffBody.TooLarge.class,
                t -> assertThat(t.limit()).isEqualTo(io.github.search5.hg4j.query.DiffLimitKind.HEAP));
        assertThat(new byte[16 << 20]).as("힙이 다시 쓸 수 있다").hasSize(16 << 20);
    }
}
