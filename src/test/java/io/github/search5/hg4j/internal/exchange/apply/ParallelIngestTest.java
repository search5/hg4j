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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * P1: receiving with manifest and filelog revisions processed in parallel gives the same result as sequential processing: identical repository content (index, data, fncache; the undo files are additionally compared down to line order), a pass from a real {@code hg verify}, and the same error for a corrupted bundle.
 */
@Tag("slow")
class ParallelIngestTest {
    private static String describe(Path repo) throws IOException {
        TreeMap<String, String> files = new TreeMap<>();
        Path store = repo.resolve(".hg").resolve("store");
        try (Stream<Path> s = Files.walk(store)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                String rel = store.relativize(p).toString();
                if (rel.startsWith("undo")) {
                    continue;
                }
                files.put(rel, java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return files.toString();
    }

    /** Receives the bundle into a copy of a fresh empty repository (created by {@code hg init}). Returns {@code "ok: "} followed by a description of the repository content on success, or the exception class and message plus the content description on failure. */
    private static String receive(Path empty, Path work, Path bundle, int lanes) throws Exception {
        Path dest = work.resolve("d" + lanes + "-" + System.nanoTime());
        copyTree(empty, dest);
        OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
        ApplyJob job = new ApplyJob(open, bundle);
        job.ingestLanes = lanes;
        try {
            ChangeApplier.apply(job);
        } catch (Exception e) {
            return e.getClass().getName() + ": " + e.getMessage() + " | " + describe(dest);
        }
        open.invalidateState();
        return "ok: " + describe(dest);
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }
    }

    private static Path build(Path dir, String name, String dagArgs, boolean newFiles) throws Exception {
        Path src = dir.resolve("src-" + name);
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        List<String> args = new ArrayList<>(List.of("-R", src.toString(), "debugbuilddag"));
        if (newFiles) {
            args.add("-n");
        }
        args.add(dagArgs);
        assertThat(TestHg.run(src, args.toArray(new String[0])).rc()).isZero();
        Path bundle = dir.resolve(name + ".hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", "null", "--type", "none-v2", bundle.toString()).rc())
                .isZero();
        return bundle;
    }

    @Test
    void receivingInParallelGivesTheSameRepositoryAsReceivingInOrder() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pingest-");
        try {
            Path empty = dir.resolve("empty");
            assertThat(TestHg.run(dir, "init", empty.toString()).rc()).isZero();
            for (var shape : new String[][] {{"files", "+80 :a +40 *a/30 +20 /a", "-n"}, {"chain", "+400", ""}}) {
                Path bundle = build(dir, shape[0], shape[1], !shape[2].isEmpty());
                String serial = receive(empty, dir, bundle, 0);
                assertThat(serial).startsWith("ok: ");
                for (int lanes : new int[] {2, 3, 5}) {
                    assertThat(receive(empty, dir, bundle, lanes)).as(shape[0] + " 줄 " + lanes).isEqualTo(serial);
                }
                // a real hg considers the resulting repository sound
                Path dest = dir.resolve("verified-" + shape[0]);
                copyTree(empty, dest);
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                ApplyJob job = new ApplyJob(open, bundle);
                job.ingestLanes = 4;
                ChangeApplier.apply(job);
                open.invalidateState();
                assertThat(TestHg.run(dir, "-R", dest.toString(), "verify", "-q").rc()).as("verify " + shape[0]).isZero();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aDamagedBundleFailsWithTheSameErrorWhetherOrNotItIsReceivedInParallel() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pingest-bad-");
        try {
            Path empty = dir.resolve("empty");
            assertThat(TestHg.run(dir, "init", empty.toString()).rc()).isZero();
            Path good = build(dir, "mixed", "+40 :a +30 *a/15 +20 /a", true);
            byte[] bytes = Files.readAllBytes(good);
            Random r = new Random(11);
            int differences = 0;
            int failures = 0;
            for (int trial = 0; trial < 70; trial++) {
                byte[] bad = bytes.clone();
                int flips = 1 + r.nextInt(3);
                for (int k = 0; k < flips; k++) {
                    bad[64 + r.nextInt(bad.length - 64)] ^= (byte) (1 << r.nextInt(8));
                }
                Path badFile = dir.resolve("bad" + trial + ".hg");
                Files.write(badFile, bad);
                String serial = receive(empty, dir, badFile, 0);
                String parallel = receive(empty, dir, badFile, 4);
                if (!serial.equals(parallel)) {
                    differences++;
                    System.err.println("serial:   " + serial.substring(0, Math.min(300, serial.length())));
                    System.err.println("parallel: " + parallel.substring(0, Math.min(300, parallel.length())));
                }
                if (!serial.startsWith("ok: ")) {
                    failures++;
                }
            }
            assertThat(differences).as("차례대로와 나란히의 결과가 다른 시도").isZero();
            assertThat(failures).as("망가뜨린 번들이 실제로 실패한 시도(시험이 의미가 있으려면 여러 번)").isGreaterThan(20);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** The lines of {@code undo} and {@code undo.backupfiles} concatenated as is. */
    private static String undoLists(Path repo) throws IOException {
        Path store = repo.resolve(".hg").resolve("store");
        return Files.readString(store.resolve("undo"), java.nio.charset.StandardCharsets.ISO_8859_1) + "----\n"
                + Files.readString(store.resolve("undo.backupfiles"), java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Builds a bundle that changes 40 files across 200 revisions; some files outgrow the inline revlog limit midway and switch to separate data files. */
    private static Path manyFilesBundle(Path dir) throws Exception {
        Path src = dir.resolve("src40");
        Path bundle = dir.resolve("src40.hg");
        Random r = new Random(40);
        try (Hg hg = Hg.init().setDirectory(src).call()) {
            io.github.search5.hg4j.NodeId parent = null;
            for (int rev = 0; rev < 200; rev++) {
                var commit = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent))
                        .setUser(new HgUser("t <t@example.org>")).setMessage("r" + rev)
                        .setDate(java.time.OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, java.time.ZoneOffset.UTC));
                for (int f = 0; f < 40; f++) {
                    if (rev > 0 && (rev + f) % 5 != 0) {
                        continue;
                    }
                    byte[] content = ("file " + f + " rev " + rev + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (f % 7 == 0 && rev % 50 == 0 && rev > 0) {
                        content = new byte[140_000];
                        r.nextBytes(content);
                    }
                    commit.addChange(new FileChange.Put("f" + f, FileContent.of(content), null));
                }
                parent = commit.call().node();
            }
            hg.bundle().setAll(true).setOutput(bundle).call();
        }
        return bundle;
    }

    @Test
    void theUndoListsHaveTheSameLineOrderAsReceivingInOrderEveryTime() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pingest-order-");
        try {
            Path empty = dir.resolve("empty");
            assertThat(TestHg.run(dir, "init", empty.toString()).rc()).isZero();
            Path bundle = manyFilesBundle(dir);
            String serial = null;
            int differences = 0;
            for (int trial = 0; trial <= 20; trial++) {
                Path dest = dir.resolve("o" + trial);
                copyTree(empty, dest);
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                ApplyJob job = new ApplyJob(open, bundle);
                job.ingestLanes = trial == 0 ? 0 : 4;
                ChangeApplier.apply(job);
                if (trial == 0) {
                    serial = undoLists(dest);
                    assertThat(serial).contains("data/f39.i").contains("data/f7.i");
                } else if (!undoLists(dest).equals(serial)) {
                    differences++;
                }
                if (trial == 20) {
                    assertThat(TestHg.run(dir, "-R", dest.toString(), "verify", "-q").rc()).isZero();
                    assertThat(TestHg.run(dir, "-R", dest.toString(), "rollback", "-f").rc()).isZero();
                    assertThat(TestHg.run(dir, "-R", dest.toString(), "log", "-q").out()).isEmpty();
                }
            }
            assertThat(differences).as("20번 가운데 줄 순서가 차례대로 받은 것과 다른 횟수").isZero();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
