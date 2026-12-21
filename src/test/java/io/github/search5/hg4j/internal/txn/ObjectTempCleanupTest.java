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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Cleanup of temporary files left in the object folder by a process that died while writing an object (S09 L-4a). Files being written by another live process
 * and files that do not belong to this library are not deleted.
 */
@Tag("serial")
class ObjectTempCleanupTest {
    private static final int LENGTH = 1_000_000;

    private static List<String> files(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString()).sorted().toList();
        }
    }

    private static Path repo(Path root) throws Exception {
        Path repo = root.resolve("r");
        ProcSupport.Out o = ProcSupport.hg(root, "init", repo.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return repo;
    }

    private static void recover(Path repo) throws Exception {
        try (Hg hg = Hg.open(repo, ProcSupport.options())) {
            hg.recover().call();
        }
    }

    private static ObjectDir dir(String kind, Path folder) {
        return kind.equals("lfs") ? LfsObjectDir.at(folder) : LargefileDir.at(folder);
    }

    private static String name(String kind) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(kind.equals("lfs") ? "SHA-256" : "SHA-1").digest(new byte[LENGTH]));
    }

    @Test
    void temporaryObjectsOfADeadWriterAreRemovedByRecover() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("otc");
        try {
            Path repo = repo(root);
            for (String[] c : new String[][] {{"lfs", "store/lfs/objects"}, {"largefiles", "largefiles"}}) {
                Path folder = repo.resolve(".hg").resolve(c[1]);
                for (String how : List.of("put", "store")) {
                    assertThat(ProcSupport.java(Writer.class, c[0], folder.toString(), how).rc()).isEqualTo(9);
                    assertThat(files(folder)).as("죽은 프로세스가 남긴 것").isNotEmpty();
                    Files.writeString(folder.resolve("tmp-keep"), "남의 파일");
                    recover(repo);
                    assertThat(files(folder)).as(c[0] + " " + how).containsExactly("tmp-keep");
                    Files.delete(folder.resolve("tmp-keep"));
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void theNextWriterRemovesWhatADeadWriterLeftInAFolderOutsideAnyRepository() throws Exception {
        Path root = SafeFiles.newTempDir("otc");
        try {
            Path cache = root.resolve("cache");
            assertThat(ProcSupport.java(Writer.class, "lfs", cache.toString(), "put").rc()).isEqualTo(9);
            assertThat(files(cache)).isNotEmpty();
            LfsObjectDir.at(cache).put(name("lfs"), new java.io.ByteArrayInputStream(new byte[LENGTH]), LENGTH, -1);
            String n = name("lfs");
            assertThat(files(cache)).containsExactly(n.substring(0, 2) + "/" + n.substring(2));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void theTemporaryObjectOfALiveWriterIsKept() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("otc");
        try {
            Path repo = repo(root);
            Path folder = repo.resolve(".hg/store/lfs/objects");
            Path mark = root.resolve("mark");
            Path go = root.resolve("go");
            Process p = ProcSupport.javaBackground(root.resolve("child.log"), Writer.class, "lfs", folder.toString(), "put",
                    mark.toString(), go.toString());
            try {
                ProcSupport.await(mark, 30_000);
                List<String> during = files(folder);
                assertThat(during).isNotEmpty();
                recover(repo);
                LfsObjectDir.at(folder).store(new java.io.ByteArrayInputStream(new byte[] {1}), -1);
                assertThat(files(folder)).containsAll(during);
                Files.createFile(go);
                assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(p.exitValue()).as(Files.readString(root.resolve("child.log"))).isZero();
            } finally {
                p.destroyForcibly();
            }
            assertThat(files(folder)).hasSize(2).allMatch(f -> f.matches("[0-9a-f]{2}/[0-9a-f]{62}"));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void theHalfMadeBundleOfADeadProcessIsRemoved() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("otc");
        try {
            Path repo = repo(root);
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                ProcSupport.libCommit(hg, null, "f", "f\n", null);
            }
            for (Path folder : List.of(root.resolve("out"), repo.resolve(".hg/bundle-cache"))) {
                Files.createDirectories(folder);
                Files.writeString(folder.resolve(".hg4j-bundle-mine.tmp"), "남의 파일");
                assertThat(ProcSupport.java(Bundler.class, repo.toString(), folder.resolve("b.hg").toString(), "die").rc()).isEqualTo(9);
                assertThat(files(folder)).hasSizeGreaterThan(1);
                if (folder.endsWith("bundle-cache")) {
                    recover(repo);
                    assertThat(files(folder)).containsExactly(".hg4j-bundle-mine.tmp");
                    assertThat(ProcSupport.java(Bundler.class, repo.toString(), folder.resolve("b.hg").toString(), "die").rc())
                            .isEqualTo(9);
                }
                // recreating it in the same folder deletes it
                assertThat(ProcSupport.java(Bundler.class, repo.toString(), folder.resolve("b.hg").toString(), "ok").rc()).isZero();
                assertThat(files(folder)).containsExactly(".hg4j-bundle-mine.tmp", "b.hg");
                assertThat(Files.getPosixFilePermissions(folder.resolve("b.hg")))
                        .isEqualTo(Files.getPosixFilePermissions(folder.resolve(".hg4j-bundle-mine.tmp")));
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    public static final class Bundler {
        private Bundler() {}

        public static void main(String[] a) throws Exception {
            var layout = io.github.search5.hg4j.internal.store.RepoLayout.open(Path.of(a[0]));
            var cl = new java.util.ArrayList<byte[]>();
            try (Hg hg = Hg.open(Path.of(a[0]), ProcSupport.options())) {
                cl.add(hg.tip().call().toBytes());
            }
            io.github.search5.hg4j.internal.exchange.BundleMaker.make(layout, "none-v2", cl, node -> (byte) 1, Path.of(a[1]), o -> {
                if (a[2].equals("die")) {
                    Runtime.getRuntime().halt(9);
                }
                return o;
            }, false);
            System.exit(0);
        }
    }

    /** Another JVM that writes one object. Without mark and go it ends midway; with them it creates mark midway, waits for go and then finishes writing. */
    public static final class Writer {
        private Writer() {}

        public static void main(String[] a) throws Exception {
            ObjectDir dir = dir(a[0], Path.of(a[1]));
            InputStream body = new InputStream() {
                private int given;
                private boolean paused;

                @Override
                public int read() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (given >= LENGTH) {
                        return -1;
                    }
                    if (given >= LENGTH / 2 && !paused) {
                        paused = true;
                        if (a.length < 5) {
                            Runtime.getRuntime().halt(9);
                        }
                        Files.createFile(Path.of(a[3]));
                        try {
                            ProcSupport.await(Path.of(a[4]), 60_000);
                        } catch (InterruptedException e) {
                            throw new IOException(e);
                        }
                    }
                    int n = Math.min(len, LENGTH - given);
                    java.util.Arrays.fill(b, off, off + n, (byte) 0);
                    given += n;
                    return n;
                }
            };
            if (a[2].equals("put")) {
                dir.put(name(a[0]), body, LENGTH, -1);
            } else {
                dir.store(body, -1);
            }
            System.exit(0);
        }
    }
}
