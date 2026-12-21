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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.spi.HgEvent;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Mismatches found by the S03 and S06 specification audit (AUD-B1b) in the SSH transport. */
class AudB1bSshTest {
    private static final String LAST = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private Path work;
    private Path repo;
    private final List<HgEvent> events = new ArrayList<>();

    @BeforeEach
    void copy() throws Exception {
        work = SafeFiles.newTempDir("audb1b-");
        repo = work.resolve("r");
        Files.move(Vectors.bundle("S05", "repos.tar.xz").freshCopy("W1-linear").resolve("W1-linear"), repo);
    }

    @AfterEach
    void clean() throws Exception {
        SafeFiles.deleteTree(work);
    }

    private static String frame(String cmd, String... nameValue) {
        StringBuilder sb = new StringBuilder(cmd).append('\n');
        for (int i = 0; i < nameValue.length; i += 2) {
            sb.append(nameValue[i]).append(' ').append(nameValue[i + 1].length()).append('\n').append(nameValue[i + 1]);
        }
        return sb.toString();
    }

    private void rc(String text) throws IOException {
        Files.writeString(repo.resolve(".hg/hgrc"), text);
    }

    private OpenOptions options(HgLimits limits) {
        HgEnvironment.Builder b = HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).eventListener(events::add);
        if (limits != null) {
            b.limits(limits);
        }
        return OpenOptions.defaults().environment(b.build());
    }

    private record Reply(String out, String err) {}

    private Reply session(String in, HgLimits limits, String hgrc) throws Exception {
        rc("");
        try (Hg hg = Hg.open(repo, options(limits))) {
            HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
            rc(hgrc);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            server.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.ISO_8859_1)), out, err, false);
            return new Reply(out.toString(StandardCharsets.ISO_8859_1), err.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void t54dABatchedPushkeyThatWasAppliedKeepsALaterStreamErrorInside() throws Exception {
        String cmds = "pushkey namespace=bookmarks,key=m,old=,new=" + LAST;
        String in = "batch\n* 0\ncmds " + cmds.length() + "\n" + cmds;
        try (Hg hg = Hg.open(repo, options(null))) {
            HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
            OutputStream gone = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("client went away");
                }
            };
            server.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.ISO_8859_1)), gone, null, false);
        }
        assertThat(Files.readString(repo.resolve(".hg/bookmarks"))).contains(LAST + " m");
    }

    @Test
    void t54AConfigurationBrokenAfterOpenFailsTheRequestWithoutThrowing() throws Exception {
        Reply r = session(frame("heads"), null, "not a config line\n");
        assertThat(r.out()).isEmpty();
        assertThat(r.err()).isEqualTo("abort: request failed\n");
    }

    @Test
    void t55APrelistkeysRejectionShowsTheHookOutputAndHgsAbortLine() throws Exception {
        Reply r = session(frame("listkeys", "namespace", "bookmarks"), null, "[hooks]\nprelistkeys.x = echo pre-out; exit 3\n");
        assertThat(r.out()).isEmpty();
        assertThat(r.err()).isEqualTo("pre-out\nabort: prelistkeys.x hook exited with status 3\n");
    }

    @Test
    void h29AnInlineBundleHookRejectionShowsHgsAbortLine() throws Exception {
        Files.createDirectories(repo.resolve(".hg/bundle-cache"));
        Files.writeString(repo.resolve(".hg/bundle-cache/b"), "zz");
        Reply r = session(frame("get_cached_bundle_inline", "path", "b"), null,
                "[hooks]\npretransmit-inline-clone-bundle = echo tx-out; exit 4\n");
        assertThat(r.out()).isEmpty();
        assertThat(r.err()).isEqualTo("tx-out\nabort: pretransmit-inline-clone-bundle hook exited with status 4\n");
    }

    @Test
    void c20AnUnreadableLockTimeoutDoesNotFailARequestThatTakesNoLock() throws Exception {
        Reply r = session(frame("heads"), null, "[ui]\ntimeout = abc\n");
        assertThat(r.out()).startsWith("82\n" + LAST);
    }

    @Test
    void c20AnUnreadableLockTimeoutStillFailsAWrite() throws Exception {
        Reply r = session(frame("pushkey", "namespace", "bookmarks", "key", "m", "old", "", "new", LAST), null,
                "[ui]\ntimeout = abc\n");
        assertThat(r.out()).isEmpty();
        assertThat(Files.exists(repo.resolve(".hg/bookmarks")) ? Files.readString(repo.resolve(".hg/bookmarks")) : "").doesNotContain(LAST + " m\n");
    }

    @Test
    void h21APythonPostHookIsNotSkippedSilently() throws Exception {
        session(frame("listkeys", "namespace", "bookmarks"), null, "[hooks]\nlistkeys.p = python:mod.fn\n");
        assertThat(events).anySatisfy(e -> assertThat(e.toString()).contains("listkeys.p"));
    }

    @Test
    void t49TheNamesInsideAStarArgumentCountAgainstTheArgumentLimit() throws Exception {
        StringBuilder in = new StringBuilder("getbundle\n* 3\n");
        for (int i = 0; i < 3; i++) {
            in.append("n".repeat(900)).append(i).append(" 0\n");
        }
        Reply r = session(in.toString(), HgLimits.builder().requestArgumentMaxBytes(1024).build(), "");
        assertThat(r.out()).isEmpty();
        assertThat(r.err()).startsWith("abort: ");
    }

    /**
     * C-24, C-24a: an extension disabled with {@code !} is off, so a repository with lfs disabled does not accept lfs
     * revisions.
     */
    @Test
    void c24ADisabledLfsExtensionDoesNotAcceptLfsRevisions() throws Exception {
        Path src = work.resolve("src");
        Path dst = work.resolve("dst");
        Path bundle = work.resolve("b.hg");
        String lfs = "--config=extensions.lfs=";
        hg("init", lfs, src.toString());
        Files.writeString(src.resolve("big"), "x".repeat(100));
        hg("-R", src.toString(), lfs, "--config=lfs.track=all()", "--config=lfs.url=null://", "commit", "-Aqm", "c", "-u", "t", "-d", "0 0");
        hg("-R", src.toString(), lfs, "--config=lfs.url=null://", "bundle", "-q", "-a", "-t", "none-v2", bundle.toString());
        hg("init", dst.toString());
        Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nlfs = !\n");
        byte[] body = withReplycaps(Files.readAllBytes(bundle));
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        in.writeBytes((frame("unbundle", "heads", "666f726365") + body.length + "\n").getBytes(StandardCharsets.ISO_8859_1));
        in.writeBytes(body);
        in.writeBytes("0\n".getBytes(StandardCharsets.ISO_8859_1));
        try (Hg hg = Hg.open(dst, options(null))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HgSshServer.builder(hg, HgServerPolicy.defaults()).build()
                    .handle(new ByteArrayInputStream(in.toByteArray()), out, new ByteArrayOutputStream(), false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).contains("the repository does not accept lfs revisions");
        }
    }

    /** Inserts the empty {@code replycaps} part that a push body must contain right after the header. */
    private static byte[] withReplycaps(byte[] bundle) throws IOException {
        int params = java.nio.ByteBuffer.wrap(bundle, 4, 4).getInt();
        assertThat(params).isZero();
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream d = new java.io.DataOutputStream(all);
        d.write(bundle, 0, 8);
        byte[] type = "replycaps".getBytes(StandardCharsets.US_ASCII);
        d.writeInt(1 + type.length + 4 + 2);
        d.writeByte(type.length);
        d.write(type);
        d.writeInt(1000);
        d.writeShort(0);
        d.writeInt(0);
        d.write(bundle, 8, bundle.length - 8);
        return all.toByteArray();
    }

    private void hg(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", "/usr/bin/hg"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile()).inheritIO();
        pb.environment().put("HGRCPATH", "");
        assertThat(pb.start().waitFor()).isZero();
    }

    /**
     * S03 8.5, D-12: when a pre-close or lock hook rejects the {@code pushkey} command, the reply is the answer {@code
     * 0} plus the message, not {@code fail}.
     */
    @Test
    void d12APushkeyRejectedByAPretxncloseHookAnswersZeroAndTheMessage() throws Exception {
        Reply r = session(frame("pushkey", "namespace", "bookmarks", "key", "m", "old", "", "new", LAST) + frame("heads"), null,
                "[hooks]\npretxnclose.no = echo why; exit 5\n");
        assertThat(r.out()).startsWith("2\n0\n82\n");
        assertThat(r.err()).contains("why\n").contains("abort: pretxnclose.no hook exited with status 5\n");
    }

    @Test
    void d12APushkeyRejectedByALockHookAnswersZero() throws Exception {
        Reply r = session(frame("pushkey", "namespace", "bookmarks", "key", "m", "old", "", "new", LAST), null,
                "[hooks]\nprelock = exit 5\n");
        assertThat(r.out()).isEqualTo("2\n0\n");
        assertThat(r.err()).contains("abort: prelock hook exited with status 5\n");
    }

    /**
     * H-17a: when pre-close hook output of the {@code pushkey} command exceeds the limit, the command is rejected
     * before closing; for a post hook the output is truncated and the truncation is reported.
     */
    @Test
    void h17aThePushkeyCommandLimitsHookOutput() throws Exception {
        String in = frame("pushkey", "namespace", "bookmarks", "key", "m", "old", "", "new", LAST);
        Reply before = session(in, null, "[hooks]\nprepushkey = head -c 17000000 /dev/zero\n");
        assertThat(before.out()).isEqualTo("2\n0\n");
        assertThat(before.err()).endsWith("warning: hook output truncated at 16 MiB\nabort: prepushkey hook output exceeds the limit\n");
        Reply after = session(in, null, "[hooks]\npushkey = head -c 17000000 /dev/zero\n");
        assertThat(after.out()).isEqualTo("2\n1\n");
        assertThat(after.err()).endsWith("\nwarning: hook output truncated at 16 MiB\n");
    }
}
