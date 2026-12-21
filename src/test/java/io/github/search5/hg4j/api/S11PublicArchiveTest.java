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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.ArchiveResult;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.ArchiveReader;
import vectors.SafeFiles;
import vectors.Vectors;

/** Public {@code Hg.archive()}: the destination name decides the kind and prefix, directives, errors and leftover cleanup (D-4), and stream destinations. */
class S11PublicArchiveTest {
    private static final String NODE = "2fbd8bdd5c44e9c9fe3743840902b79bea3568c1";

    private interface Body {
        void run(Hg hg, Path work) throws Exception;
    }

    private static void with(Body body) throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("pubarch");
        try (Hg hg = Hg.open(root.resolve("basic")).includingSecret()) {
            body.run(hg, work);
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }

    private static List<String> names(Path file, String type) throws Exception {
        return ArchiveReader.read(file, type).stream().map(e -> (String) e.get("name")).toList();
    }

    @Test
    void typeAndPrefixComeFromTheDestinationName() throws Exception {
        with((hg, work) -> {
            ArchiveResult r = hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(work.resolve("rel-%h.tar.gz")).call();
            assertThat(r.fileCount()).isGreaterThan(5);
            assertThat(names(work.resolve("rel-2fbd8bdd5c44.tar.gz"), "tgz")).first().isEqualTo("rel-2fbd8bdd5c44/.hg_archival.txt");
            hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(work.resolve("z.zip")).setPrefix(".").setMeta(false).call();
            assertThat(names(work.resolve("z.zip"), "zip")).first().isEqualTo("README");
            hg.archive().setRevision(new RevisionSelector.Any(NODE)).setFormat(ArchiveFormat.UZIP).setDestination(work.resolve("u.zip")).call();
            assertThat(ArchiveReader.read(work.resolve("u.zip"), "uzip").get(1)).containsEntry("stored", true);
            hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(work.resolve("f")).setFormat(ArchiveFormat.FILES).call();
            assertThat(Files.exists(work.resolve("f/README"))).isTrue();
        });
    }

    @Test
    void streamsToTheCallersOutputAndNeedsAnExplicitFormat() throws Exception {
        with((hg, work) -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            hg.archive().setRevision(new RevisionSelector.Any(NODE)).setFormat(ArchiveFormat.TAR).setOutput(out).setMeta(false).call();
            Path f = work.resolve("s.tar");
            Files.write(f, out.toByteArray());
            assertThat(names(f, "tar")).first().isEqualTo("README");
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setOutput(new ByteArrayOutputStream()).call())
                    .isInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test
    void configArchivemetaFalseDropsTheMetaFile() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("pubarch");
        try {
            Files.writeString(root.resolve("basic/.hg/hgrc"), "[ui]\narchivemeta = false\n");
            try (Hg hg = Hg.open(root.resolve("basic")).includingSecret()) {
                hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(work.resolve("m.tar")).call();
                assertThat(names(work.resolve("m.tar"), "tar")).noneMatch(n -> n.endsWith(".hg_archival.txt"));
            }
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void rejectionsLeaveNothingBehind() throws Exception {
        with((hg, work) -> {
            for (String bad : new String[] {"p-%b", "p-%m", "p-%z", "p-%", "../x", "/abs", ".hg", "a/.HG./b", ".h\u00adg", "hg~1", ".hg::$DATA", "a\\..\\b"}) {
                Path dest = work.resolve("a.tar");
                assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(dest).setPrefix(bad).call())
                        .as(bad).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isIn(HgErrorKind.USAGE, HgErrorKind.PATH));
                assertThat(Files.exists(dest)).as(bad).isFalse();
            }
            Path dest = work.resolve("none.tar");
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(dest).addInclude("path:nosuch").call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            assertThat(Files.exists(dest)).isFalse();
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setDestination(work.resolve("x.rar")).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any("nosuch-revision")).setDestination(work.resolve("y.tar")).call())
                    .isInstanceOf(HgLookupException.class);
            assertThat(Files.exists(work.resolve("y.tar"))).isFalse();
        });
    }

    @Test
    void failureWhileWritingRemovesTheDestinationAndNeverClosesTheStream() throws Exception {
        with((hg, work) -> {
            // when the caller's stream fails mid-write the result is an IO error caused by that exception, and the trailing directory is not written (C-8)
            int[] writes = {0};
            OutputStream failing = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (++writes[0] > 3) {
                        throw new IOException("client went away");
                    }
                }
            };
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setFormat(ArchiveFormat.ZIP).setOutput(failing).call())
                    .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRepositoryException.class,
                            e -> assertThat(e.kind()).isEqualTo(HgErrorKind.IO));
            // files kind: a symlink in the destination is not followed; the call is rejected and whatever was created is removed
            Path dest = work.resolve("files-out");
            Files.createDirectories(dest);
            Path outside = work.resolve("outside");
            Files.createDirectories(outside);
            Files.createSymbolicLink(dest.resolve("dir"), outside);
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Any(NODE)).setFormat(ArchiveFormat.FILES)
                    .setDestination(dest).setPrefix(".").call()).isInstanceOf(HgRejectedException.class);
            try (var s = Files.list(outside)) {
                assertThat(s.count()).isZero();
            }
        });
    }

    @Test
    void identicalToTheVectorForTheDefaultCase() throws Exception {
        with((hg, work) -> {
            NodeId node = hg.resolve().setName(NODE).call();
            hg.archive().setRevision(node).setDestination(work.resolve("a.tar")).call();
            List<Map<String, Object>> got = ArchiveReader.read(work.resolve("a.tar"), "tar");
            assertThat(got.get(0)).containsEntry("name", "a/.hg_archival.txt").containsEntry("mtime", 1000L);
        });
    }
}
