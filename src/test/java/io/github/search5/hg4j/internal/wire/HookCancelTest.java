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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.CommitCommand;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.write.WriteSupport;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vectors.SafeFiles;

/**
 * Cancellation terminates a running shell hook together with its child processes (S14 M-8, S16 R-6; hg has no cancellation, so this is a server contract).
 * For a hook that may reject, the repository stays unchanged and the result is {@code CANCELLED}. The hook records the child pid
 * in a file and then waits 60 seconds.
 */
@Tag("serial") // depends on timing and processes
@Timeout(120)
class HookCancelTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** A hook that leaves children and grandchildren running below the shell. */
    private static final String HANG = "sh -c 'sleep 60 & echo $! >> ../pids; wait'; echo done";

    private Path work;
    private Path dir;
    private NodeId base;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("hookcancel");
        dir = work.resolve("r");
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        try (Hg hg = Hg.open(dir, options())) {
            base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("f", FileContent.of(new byte[] {'a', '\n'}), null)).call().node();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        for (long pid : pids()) {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
        SafeFiles.deleteTree(work);
    }

    private void hooks(String text) throws IOException {
        Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\n" + text);
    }

    private long[] pids() throws IOException {
        Path p = work.resolve("pids");
        return Files.exists(p) ? Files.readAllLines(p).stream().mapToLong(Long::parseLong).toArray() : new long[0];
    }

    /** Becomes true once the hook has started its child. */
    private BooleanSupplier whenHanging() {
        return () -> {
            try {
                return pids().length > 0;
            } catch (IOException | NumberFormatException e) {
                return false;
            }
        };
    }

    private void assertChildrenGone() throws Exception {
        assertThat(pids()).isNotEmpty();
        for (long pid : pids()) {
            for (int i = 0; i < 100 && alive(pid); i++) {
                Thread.sleep(20);
            }
            assertThat(alive(pid)).as("훅의 자식 %d", pid).isFalse();
        }
    }

    /** A process that has ended but not yet been reaped (zombie) counts as dead. */
    private static boolean alive(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc/" + pid + "/stat"));
            return stat.charAt(stat.lastIndexOf(')') + 2) != 'Z';
        } catch (IOException e) {
            return false;
        }
    }

    private Map<String, String> state() throws IOException {
        Map<String, String> out = new TreeMap<>();
        Path hg = dir.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || Files.isDirectory(p) || rel.startsWith("last-message")) {
                    continue;
                }
                out.put(rel, HexFormat.of().formatHex(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    private CommitCommand second(Hg hg) {
        return hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("two").setDate(WHEN)
                .addChange(new FileChange.Put("g", FileContent.of(new byte[] {'b', '\n'}), null));
    }

    private void commitCancelled(String hook) throws Exception {
        hooks(hook + " = " + HANG + "\n");
        Map<String, String> before = state();
        long start = System.nanoTime();
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg).setProgressMonitor(whenHanging()::getAsBoolean);
            assertThatThrownBy(c::call).isInstanceOfSatisfying(HgCancelledException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
        }
        assertThat(System.nanoTime() - start).isLessThan(10_000_000_000L);
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    @Test
    void precommit_훅_중의_취소() throws Exception {
        commitCancelled("precommit");
    }

    @Test
    void pretxncommit_훅_중의_취소() throws Exception {
        commitCancelled("pretxncommit");
    }

    @Test
    void pretxnclose_훅_중의_취소() throws Exception {
        commitCancelled("pretxnclose");
    }

    @Test
    void 잠금_훅_중의_취소() throws Exception {
        commitCancelled("prelock");
    }

    /** Cancellation also kills a process orphaned when the intermediate shell exits immediately (double fork) (S03 H-8b). */
    @Test
    void 두_번_갈라_띄운_프로세스도_끝낸다() throws Exception {
        hooks("pretxncommit = ( sleep 60 >/dev/null 2>&1 & echo $! >> ../pids ); sleep 60\n");
        Map<String, String> before = state();
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg).setProgressMonitor(whenHanging()::getAsBoolean);
            assertThatThrownBy(c::call).isInstanceOfSatisfying(HgCancelledException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
        }
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    @Test
    void recover_의_잠금_훅도_스레드_인터럽트가_끝낸다() throws Exception {
        Files.writeString(dir.resolve(".hg/store/journal"), "");
        hooks("prelock = " + HANG + "\n");
        interruptWhenHanging(Thread.currentThread());
        try (Hg hg = Hg.open(dir, options())) {
            assertThatThrownBy(() -> hg.recover().call()).isInstanceOf(Exception.class);
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
        assertThat(dir.resolve(".hg/store/journal")).exists();
        assertThat(dir.resolve(".hg/store/lock")).doesNotExist();
        assertChildrenGone();
    }

    @Test
    void rollback_의_훅은_스레드_인터럽트가_끝낸다() throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            second(hg).call();
        }
        hooks("prelock = " + HANG + "\n");
        Map<String, String> before = state();
        interruptWhenHanging(Thread.currentThread());
        try (Hg hg = Hg.open(dir, options())) {
            assertThatThrownBy(() -> hg.rollback().call()).isInstanceOf(Exception.class);
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    private void interruptWhenHanging(Thread caller) {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 500 && !whenHanging().getAsBoolean(); i++) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
            caller.interrupt();
        });
        t.setDaemon(true);
        t.start();
    }

    @Test
    void 마감_시간은_TIMEOUT_이다() throws Exception {
        hooks("pretxncommit = " + HANG + "\n");
        Map<String, String> before = state();
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg).setTimeout(java.time.Duration.ofSeconds(3));
            assertThatThrownBy(c::call).isInstanceOfSatisfying(HgCancelledException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT));
        }
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    @Test
    void 스레드_인터럽트도_훅을_끝낸다() throws Exception {
        hooks("pretxncommit = " + HANG + "\n");
        Map<String, String> before = state();
        Thread caller = Thread.currentThread();
        Thread interrupter = new Thread(() -> {
            for (int i = 0; i < 500 && !whenHanging().getAsBoolean(); i++) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
            caller.interrupt();
        });
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg);
            interrupter.start();
            assertThatThrownBy(c::call).isInstanceOf(HgCancelledException.class);
        }
        assertThat(Thread.interrupted()).isTrue();
        interrupter.join();
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    @Test
    void 사후_훅은_유예_뒤에_끝나고_커밋은_남는다() throws Exception {
        hooks("commit = " + HANG + "\n");
        long start = System.nanoTime();
        try (Hg hg = Hg.open(dir, options())) {
            assertThat(second(hg).setProgressMonitor(whenHanging()::getAsBoolean).call().node()).isNotNull();
        }
        assertThat(System.nanoTime() - start).isBetween(4_000_000_000L, 20_000_000_000L);
        assertChildrenGone();
    }

    @Test
    void 되돌리는_중의_txnabort_훅도_유예_뒤에_끝난다() throws Exception {
        hooks("pretxncommit = " + HANG + "\ntxnabort = sleep 60\n");
        Map<String, String> before = state();
        long start = System.nanoTime();
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg).setProgressMonitor(whenHanging()::getAsBoolean);
            assertThatThrownBy(c::call).isInstanceOf(HgCancelledException.class);
        }
        assertThat(System.nanoTime() - start).isLessThan(20_000_000_000L);
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void 셸이_먼저_끝나고_자식이_출력을_쥔_훅의_취소() throws Exception {
        hooks("pretxncommit = sleep 60 & echo $! >> ../pids; sleep 1\n");
        Map<String, String> before = state();
        long hang = System.nanoTime() + 2_000_000_000L;
        try (Hg hg = Hg.open(dir, options())) {
            CommitCommand c = second(hg).setProgressMonitor(() -> System.nanoTime() > hang);
            assertThatThrownBy(c::call).isInstanceOf(HgCancelledException.class);
        }
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    private HookRunner runner() throws Exception {
        return WriteSupport.runner(WireReplay.open(dir), null);
    }

    @Test
    void 취소되지_않은_훅의_출력과_종료_상태는_그대로다() throws Exception {
        hooks("pretxncommit.a = echo one; echo two >&2; sleep 1; echo three\nprecommit = head -c 3000000 /dev/zero; exit 3\n");
        HookRunner r = runner().withCancel(() -> false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(r.run("pretxncommit", Map.of(), null, out).rejected()).isFalse();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("one\ntwo\nthree\n");
        out.reset();
        HookResult bad = r.run("precommit", Map.of(), null, out);
        assertThat(bad.message()).isEqualTo("precommit hook exited with status 3");
        assertThat(out.size()).isEqualTo(3_000_000);
    }

    @Test
    void 조회_훅_prelistkeys_와_preoutgoing_의_취소() throws Exception {
        hooks("prelistkeys = " + HANG + "\npreoutgoing = " + HANG + "\n");
        for (String type : new String[] {"prelistkeys", "preoutgoing"}) {
            Files.deleteIfExists(work.resolve("pids"));
            HookRunner r = runner().withCancel(whenHanging());
            assertThatThrownBy(() -> r.run(type, Map.of(), null, new ByteArrayOutputStream()))
                    .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertChildrenGone();
        }
    }

    @Test
    void wire_의_listkeys_요청도_취소를_훅에_전한다() throws Exception {
        hooks("prelistkeys = " + HANG + "\n");
        WireServer server = new WireServer(WireReplay.open(dir), new WireOptions());
        WireRequest q = WireRequest.of("listkeys", WireRequest.Transport.HTTP).arg("namespace", "bookmarks")
                .cancelled(whenHanging());
        AtomicBoolean answered = new AtomicBoolean();
        try (WireResponse resp = server.execute(q)) {
            answered.set(resp.kind() == WireResponse.Kind.TEXT);
        } catch (IOException | RuntimeException expected) {
            // Cancellation shows up as a failure answer or an exception
        }
        assertThat(answered).isFalse();
        assertChildrenGone();
    }

    private byte[] bundleOfSecond() throws Exception {
        Path other = work.resolve("o");
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Files.copy(p, other.resolve(dir.relativize(p).toString()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        try (Hg hg = Hg.open(other, options())) {
            second(hg).call();
            Path file = work.resolve("b.hg");
            hg.bundle().setBase(java.util.List.of(base)).setOutput(file)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v1")).call();
            return Files.readAllBytes(file);
        }
    }

    private void pushCancelled(String hook) throws Exception {
        byte[] bundle = bundleOfSecond();
        hooks(hook + " = " + HANG + "\n[web]\nallow-push = *\npush_ssl = false\n");
        Map<String, String> before = state();
        WireServer server = new WireServer(WireReplay.open(dir), new WireOptions());
        WireRequest q = WireRequest.of("unbundle", WireRequest.Transport.HTTP).arg("heads", "666f726365")
                .body(new java.io.ByteArrayInputStream(bundle)).cancelled(whenHanging());
        long start = System.nanoTime();
        try (WireResponse resp = server.execute(q)) {
            resp.writeTo(new ByteArrayOutputStream());
        } catch (IOException | RuntimeException expected) {
            // A rejection answer or an exception
        }
        assertThat(System.nanoTime() - start).isLessThan(10_000_000_000L);
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }

    @Test
    void push_수신의_prechangegroup_훅_취소() throws Exception {
        pushCancelled("prechangegroup");
    }

    @Test
    void push_수신의_pretxnchangegroup_훅_취소() throws Exception {
        pushCancelled("pretxnchangegroup");
    }

    @Test
    void 병합의_pretxncommit_훅_취소() throws Exception {
        NodeId left;
        NodeId right;
        try (Hg hg = Hg.open(dir, options())) {
            left = second(hg).call().node();
            right = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("three").setDate(WHEN)
                    .addChange(new FileChange.Put("h", FileContent.of(new byte[] {'c', '\n'}), null)).call().node();
        }
        hooks("pretxncommit = " + HANG + "\n");
        Map<String, String> before = state();
        try (Hg hg = Hg.open(dir, options())) {
            var m = hg.merge().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(WHEN)
                    .setProgressMonitor(whenHanging()::getAsBoolean);
            assertThatThrownBy(m::call).isInstanceOf(HgCancelledException.class);
        }
        assertThat(state()).isEqualTo(before);
        assertChildrenGone();
    }
}
