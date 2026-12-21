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
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Cleanup of receive temporary files left by a process that died (S08 R-111b). */
@Tag("serial")
class ReceiveTempCleanupTest {
    private static List<String> hgDirNames(Path repo) throws IOException {
        try (Stream<Path> s = Files.list(repo.resolve(".hg"))) {
            return s.map(p -> String.valueOf(p.getFileName()))
                    .filter(n -> n.endsWith(".tmp") || n.endsWith(".live") || n.endsWith(".x") || n.startsWith("stream-")).toList();
        }
    }

    private static Path repo(Path root) throws Exception {
        Path repo = root.resolve("r");
        ProcSupport.Out o = ProcSupport.hg(root, "init", repo.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return repo;
    }

    @Test
    void workFilesLeftByADeadApplyAreRemovedByRecover() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("rtc");
        try {
            Path repo = repo(root);
            for (String n : List.of("recv-delta-1.tmp", "recv-base-1.tmp", "recv-text-1.tmp", "recv-texts-1.tmp", "recv-needed-1.tmp",
                    "recv-clentries-1.tmp", "stream-fncache-1.tmp")) {
                Files.writeString(repo.resolve(".hg").resolve(n), "x");
            }
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                hg.recover().call();
            }
            assertThat(hgDirNames(repo)).isEmpty();
            Files.writeString(repo.resolve(".hg/recv-delta-2.tmp"), "x");
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                ProcSupport.libCommit(hg, null, "f", "f\n", null);
            }
            assertThat(hgDirNames(repo)).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** 13101 (S05 G-11a): a temporary file left by a death while swapping in the clone bundle list is deleted by recover after one hour. */
    @Test
    void anOldCloneBundleListingTemporaryIsRemovedByRecover() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("rtc");
        try {
            Path repo = repo(root);
            Path old = Files.writeString(repo.resolve(".hg/.clonebundles-0123456789abcdef.tmp"), "x");
            Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(7200)));
            Path fresh = Files.writeString(repo.resolve(".hg/.clonebundles-fedcba9876543210.tmp"), "x");
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                hg.recover().call();
            }
            assertThat(old).doesNotExist();
            assertThat(fresh).as("쓰는 중일 수 있는 것").exists();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void theCopyOfAnUnbundleStreamIsRemovedAfterTheProcessDies() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("rtc");
        try {
            Path repo = repo(root);
            assertThat(ProcSupport.java(Dies.class, repo.toString()).rc()).isEqualTo(9);
            assertThat(hgDirNames(repo)).as("죽은 프로세스가 남긴 것").isNotEmpty();
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                hg.recover().call();
            }
            assertThat(hgDirNames(repo)).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** 13105: time recover takes to clean up (scan) a flat largefiles folder of 100,000 objects. */
    @Test
    @Tag("measure")
    void recoverOverAHundredThousandLargefiles() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("rtc");
        try {
            Path repo = repo(root);
            Path objects = Files.createDirectories(repo.resolve(".hg/largefiles"));
            for (int i = 0; i < 100_000; i++) {
                Files.createFile(objects.resolve(String.format("%040x", i)));
            }
            try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                long started = System.nanoTime();
                hg.recover().call();
                System.out.println("recover " + (System.nanoTime() - started) / 1_000_000 + " ms");
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** The process ends in the middle of an unbundle from a stream input. */
    public static final class Dies {
        private Dies() {}

        public static void main(String[] a) throws Exception {
            InputStream dies = new InputStream() {
                private int given;

                @Override
                public int read() {
                    if (++given > 100_000) {
                        Runtime.getRuntime().halt(9);
                    }
                    return 'H';
                }
            };
            try (Hg hg = Hg.open(Path.of(a[0]), ProcSupport.options())) {
                hg.unbundle().setSource(dies).call();
            }
        }
    }
}
