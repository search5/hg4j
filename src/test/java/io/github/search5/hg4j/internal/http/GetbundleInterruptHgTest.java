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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.exchange.PhaseLookup;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.LockWait;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.SafeFiles;

/**
 * Failure during a response (S04 E-17, E-17a, E-90, E-91): a failure while producing a part's payload is an interruption inside that part, and a failure between
 * parts is reported as an ordinary part. Either way a real hg aborts with {@code unexpected error: response failed} and keeps nothing.
 */
class GetbundleInterruptHgTest {
    private static final String FAILED = "unexpected error: response failed";
    private static final byte[] INTERRUPT = {-1, -1, -1, -1};

    private static S06Scenes.Run hg(Path cwd, String... args) throws Exception {
        return S06Scenes.hg(S06Scenes.HG, cwd, cwd, Arrays.asList(args), 120);
    }

    /** Repository holding several files (100 KB of incompressible text each) whose last filelog has been deleted, so building the changegroup fails. */
    private static Path damagedRepo(Path work) throws Exception {
        Path repo = work.resolve("srv");
        assertThat(hg(work, "init", repo.toString()).code()).isZero();
        for (String name : List.of("a", "b", "c")) {
            byte[] data = new byte[100_000];
            new Random(name.charAt(0)).nextBytes(data);
            Files.write(repo.resolve(name), data);
        }
        assertThat(hg(repo, "commit", "-u", "t", "-A", "-m", "one").code()).isZero();
        Files.delete(repo.resolve(".hg/store/data/c.i"));
        Files.deleteIfExists(repo.resolve(".hg/store/data/c.d"));
        return repo;
    }

    private static List<byte[]> nodes(Path repo) throws Exception {
        List<byte[]> out = new ArrayList<>();
        for (String l : hg(repo, "log", "-r", "0:tip", "-T", "{node}\n").out().split("\n")) {
            out.add(Hex.decode(l.trim()));
        }
        return out;
    }

    private static int indexOf(byte[] b, byte[] sub, int from) {
        outer:
        for (int i = from; i <= b.length - sub.length; i++) {
            for (int j = 0; j < sub.length; j++) {
                if (b[i + j] != sub[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static void assertHgAbortsAndKeepsNothing(Path work, byte[] bundle, String name) throws Exception {
        Path file = work.resolve(name + ".hg");
        Files.write(file, bundle);
        Path dst = work.resolve(name + ".dst");
        assertThat(hg(work, "init", dst.toString()).code()).isZero();
        S06Scenes.Run r = hg(dst, "unbundle", file.toString());
        assertThat(r.code()).as(r.out() + r.err()).isNotZero();
        assertThat(r.out() + r.err()).contains(FAILED).doesNotContain("Traceback");
        assertThat(hg(dst, "log", "-T", "{rev} ").out()).isEmpty();
    }

    @Test
    void failureInsideThePayloadInterruptsThatPart() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("gbint-");
        try {
            Path repo = damagedRepo(work);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PhaseLookup draft = node -> 1;
            assertThatThrownBy(() -> BundleMaker.writeGetbundle(RepoLayout.open(repo), nodes(repo), draft, 2, true, w -> { }, w -> { }, out))
                    .isInstanceOf(IOException.class);
            byte[] b = out.toByteArray();
            assertThat(b.length).as("32 KiB 조각이 이미 나갔다").isGreaterThan(100_000);
            int at = indexOf(b, "error:abort".getBytes(StandardCharsets.ISO_8859_1), 0);
            // the part name follows right after the interrupt marker, the 4-byte header length and the 1-byte name length
            assertThat(Arrays.copyOfRange(b, at - 9, at - 5)).isEqualTo(INTERRUPT);
            assertThat(Arrays.copyOfRange(b, b.length - 8, b.length)).isEqualTo(new byte[8]);
            assertHgAbortsAndKeepsNothing(work, b, "inside");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void failureBetweenPartsSendsAnOrdinaryAbortPart() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("gbint-");
        try {
            Path repo = work.resolve("srv");
            assertThat(hg(work, "init", repo.toString()).code()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(hg(repo, "commit", "-u", "t", "-A", "-m", "one").code()).isZero();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> BundleMaker.writeGetbundle(RepoLayout.open(repo), nodes(repo), node -> 1, 2, true, w -> { }, w -> {
                throw new IOException("x");
            }, out)).isInstanceOf(IOException.class);
            assertThat(indexOf(out.toByteArray(), INTERRUPT, 0)).isNegative();
            assertHgAbortsAndKeepsNothing(work, out.toByteArray(), "between");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void realClientsSeeTheFailureOverHttpAndSsh() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("gbint-");
        try {
            Path repo = damagedRepo(work);
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().build()).build();
            try (Hg h = Hg.open(repo);
                    MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(h, policy).build().service(req, res))) {
                S06Scenes.Run r = hg(work, "clone", "--pull", "-U", "http://127.0.0.1:" + c.port() + "/", work.resolve("h").toString());
                assertThat(r.code()).as(r.out() + r.err()).isNotZero();
                // E-90(3), E-17a: over HTTP it is enough not to end like a success (the response may be cut so the interruption text never arrives)
                assertThat(r.out() + r.err()).containsAnyOf(FAILED, "incomplete response").doesNotContain("Traceback");
                assertThat(work.resolve("h")).doesNotExist();
            }
            try (Hg h = Hg.open(repo); SshBridge b = new SshBridge(h, java.util.Map.of(), work, true, policy)) {
                S06Scenes.Run r = hg(work, "--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg", "clone", "--pull", "-U",
                        "ssh://u@h/repo", work.resolve("s").toString());
                assertThat(r.code()).as(r.out() + r.err()).isNotZero();
                assertThat(r.out() + r.err()).contains(FAILED).doesNotContain("Traceback");
                assertThat(work.resolve("s")).doesNotExist();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** The same holds for STREAM2: if a file becomes shorter after the snapshot was taken (truncated on purpose here), the failure interrupts inside the part. */
    @Test
    void failureInsideTheStreamPartInterruptsThatPart() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("gbint-");
        try {
            Path repo = work.resolve("srv");
            assertThat(hg(work, "init", repo.toString()).code()).isZero();
            byte[] data = new byte[300_000];
            new Random(1).nextBytes(data);
            Files.write(repo.resolve("a"), data);
            assertThat(hg(repo, "commit", "-u", "t", "-A", "-m", "one").code()).isZero();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (StreamClone.Snapshot snap = StreamClone.snapshot(RepoLayout.open(repo), false, LockWait.plain(0), () -> { }, () -> { })) {
                try (FileChannel c = FileChannel.open(repo.resolve(".hg/store/data/a.d"), StandardOpenOption.WRITE)) {
                    c.truncate(100_000);
                }
                assertThatThrownBy(() -> BundleMaker.writeGetbundle(RepoLayout.open(repo), List.of(), node -> 1, 0, true,
                        w -> snap.writeV2Part(w, false), w -> { }, out)).isInstanceOf(IOException.class);
            }
            byte[] b = out.toByteArray();
            int at = indexOf(b, "error:abort".getBytes(StandardCharsets.ISO_8859_1), 0);
            assertThat(Arrays.copyOfRange(b, at - 9, at - 5)).isEqualTo(INTERRUPT);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
