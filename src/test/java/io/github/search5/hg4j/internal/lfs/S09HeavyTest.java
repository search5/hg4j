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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.lfs.LfsObjectState;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.model.FetchObjectsResult;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Large objects (JVM -Xmx256m, S09 Q-1): putting, verifying, streaming reads ({@code cat}), size, object state and local
 * adoption of a 384 MiB object do not use heap in proportion to the object size. A damaged large object fails at the end of the stream.
 */
@Tag("heavy")
class S09HeavyTest {
    private static final long LEN = 384L << 20;
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-heavy-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private static String sha256Of(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static final class Sink extends OutputStream {
        final MessageDigest md;
        long n;

        Sink() throws Exception {
            md = MessageDigest.getInstance("SHA-256");
        }

        @Override
        public void write(int b) {
            md.update((byte) b);
            n++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            md.update(b, off, len);
            n += len;
        }
    }

    @Test
    void bigObjectEndToEndInSmallHeap() throws Exception {
        String oid = sha256Of(LfsFixture.generated(LEN, 11));
        LfsPointer pointer = LfsPointer.of(oid, LEN, new TreeMap<>());
        Path srcRepo = LfsFixture.pointerRepo(tmp, "src", pointer);
        Path dstRepo = LfsFixture.pointerRepo(tmp, "dst", pointer);

        // put: stream into a temporary file, verify, then rename
        LfsObjectDir src = LfsObjectDir.of(RepoLayout.open(srcRepo));
        try (InputStream in = LfsFixture.generated(LEN, 11)) {
            assertThat(src.put(oid, in, LEN, -1).created()).isTrue();
        }
        assertThat(src.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(src.length(oid)).isEqualTo(LEN);

        // the shared read path
        try (InputStream in = LfsContent.open(src, oid, LEN)) {
            assertThat(sha256Of(in)).isEqualTo(oid);
        }

        try (Hg hg = Hg.open(srcRepo)) {
            // lookup: streaming read and size (taken from the pointer, the body is not read)
            Sink sink = new Sink();
            long n = hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").copyTo(sink);
            assertThat(n).isEqualTo(LEN);
            assertThat(HexFormat.of().formatHex(sink.md.digest())).isEqualTo(oid);
            assertThat(hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").size()).isEqualTo(LEN);
            assertThat(hg.lfsFiles().setRevision(new RevisionSelector.Rev(0)).setMode(LfsMode.ALL).setCheckObjects(true).call())
                    .singleElement().satisfies(f -> {
                        assertThat(f.objectState()).isEqualTo(LfsObjectState.PRESENT);
                        assertThat(f.size()).isEqualTo(LEN);
                    });

            // local adoption: the source is verified by streaming, then hard-linked (not copied)
            try (Hg dst = Hg.open(dstRepo)) {
                FetchObjectsResult r = dst.fetchObjects().setSourceRepository(hg).call();
                assertThat(r.fetchedCount()).isEqualTo(1);
                assertThat(r.fetchedBytes()).isEqualTo(LEN);
                assertThat(r.unfetchedObjects()).isEmpty();
            }
        }
        LfsObjectDir dst = LfsObjectDir.of(RepoLayout.open(dstRepo));
        assertThat(dst.check(oid)).isEqualTo(ObjectState.OK);
        assertThat((Integer) Files.getAttribute(dst.path(oid), "unix:nlink")).isEqualTo(2);

        // damage: if only the last byte differs, the stream ends with an error rather than success. Hard links share one file, so editing it once changes both.
        try (RandomAccessFile f = new RandomAccessFile(src.path(oid).toFile(), "rw")) {
            f.seek(LEN - 1);
            int last = f.read();
            f.seek(LEN - 1);
            f.write(last ^ 0xff);
        }
        assertThat(src.check(oid)).isEqualTo(ObjectState.CORRUPT);
        try (Hg hg = Hg.open(srcRepo)) {
            Sink sink = new Sink();
            assertThatThrownBy(() -> hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").copyTo(sink))
                    .isInstanceOf(HgException.class);
            assertThat(sink.n).isGreaterThan(0);
        }
    }

    @Test
    void sizeLimitStopsABigUploadEarly() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        try (InputStream in = LfsFixture.generated(LEN, 5)) {
            assertThatThrownBy(() -> dir.put("a".repeat(64), in, -1, 8L << 20)).isInstanceOf(ObjectStoreException.class);
        }
        assertThat(Files.walk(tmp.resolve("objs")).filter(Files::isRegularFile).count()).isZero();
    }
}
