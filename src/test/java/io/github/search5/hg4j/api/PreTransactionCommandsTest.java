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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.TransactionContext;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 D-15, the public-API {@code HookPoint.PRE_TRANSACTION}: when the application has registered it, every
 * command that writes to the repository (commit, tag, merge, squash, graft, bookmark, phase, fncache rebuild, rollback, recover, local pull, local unbundle)
 * invokes it once per request, before the lock hooks and before the transaction opens. A rejection (returning false, or throwing) opens neither lock hooks nor a transaction, leaves the repository unchanged, and fails with error kind HOOK.
 */
class PreTransactionCommandsTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String LOG_HOOKS = "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n"
            + "pretxnopen = echo pretxnopen >> .hg/hooklog\n";

    /** One scene: performs a single write on a prepared repository once the hook is armed. */
    private static final class Fixture implements AutoCloseable {
        final Path work = SafeFiles.newTempDir("ptx");
        final AtomicBoolean armed = new AtomicBoolean();
        final AtomicBoolean reject = new AtomicBoolean();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final List<String> orderProblems = Collections.synchronizedList(new ArrayList<>());
        RuntimeException abort;
        Hg hg;
        Path repo;
        NodeId base;
        NodeId a;
        NodeId b;
        Path bundle;
        Path source;

        Fixture() throws Exception {
            repo = work.resolve("r");
            HgHooks hooks = HgHooks.builder().onPreTransaction(ctx -> {
                if (!armed.get()) {
                    return true;
                }
                calls.add(ctx.operation().name());
                if (Files.exists(repo.resolve(".hg/hooklog")) || Files.exists(repo.resolve(".hg/wlock"))
                        || Files.exists(repo.resolve(".hg/store/lock"))) {
                    orderProblems.add(ctx.operation() + ": 잠금 훅이나 잠금이 먼저 있었다");
                }
                if (abort != null) {
                    throw abort;
                }
                return !reject.get();
            }).build();
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).hooks(hooks).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Files.writeString(repo.resolve(".hg/hgrc"), LOG_HOOKS, StandardCharsets.UTF_8);
            hg = Hg.open(repo, OpenOptions.defaults().environment(env));
            base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call().node();
            a = put("a");
            b = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("b").setDate(WHEN)
                    .addChange(new FileChange.Put("b", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            // the source for the local pull and unbundle
            source = work.resolve("src");
            try (Hg s = Hg.init().setDirectory(source).setOptions(OpenOptions.defaults().environment(
                    HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call()) {
                NodeId root = s.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call().node();
                s.commit().setParent(new ParentSpec.Node(root)).setUser(USER).setMessage("other").setDate(WHEN).setAllowEmpty(true).call();
                bundle = work.resolve("s.hg");
                s.bundle().setOutput(bundle).setAll(true).call();
            }
            // discard the hook records left over from setup
            Files.deleteIfExists(repo.resolve(".hg/hooklog"));
        }

        NodeId put(String name) throws Exception {
            return hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage(name).setDate(WHEN)
                    .addChange(new FileChange.Put(name, FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
        }

        /** Hash of every file except caches, locks, configuration and hook records under {@code .hg}. */
        String state() throws Exception {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            Path top = repo.resolve(".hg");
            List<Path> files;
            try (Stream<Path> w = Files.walk(top)) {
                files = w.filter(Files::isRegularFile).sorted().toList();
            }
            for (Path p : files) {
                Path rel = top.relativize(p);
                String n = p.getFileName().toString();
                if (rel.toString().startsWith("cache") || rel.toString().startsWith("wcache") || n.equals("hgrc") || n.equals("lock")
                        || n.equals("wlock") || n.equals("hooklog")) {
                    continue;
                }
                md.update(rel.toString().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Files.readAllBytes(p));
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        }

        @Override
        public void close() throws IOException {
            hg.close();
            SafeFiles.deleteTree(work);
        }
    }

    private record Op(String name, OperationKind kind, Function<Fixture, Runnable> prepare) {}

    private static Runnable unchecked(ThrowingRunnable r) {
        return () -> {
            try {
                r.run();
            } catch (Exception e) {
                PreTransactionCommandsTest.<RuntimeException>sneaky(e); // rethrows the public API's checked exception unchanged
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneaky(Throwable e) throws E {
        throw (E) e;
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static List<Op> ops() {
        List<Op> l = new ArrayList<>();
        l.add(new Op("commit", OperationKind.COMMIT, f -> unchecked(() -> f.hg.commit().setParent(new ParentSpec.Node(f.a)).setUser(USER)
                .setMessage("c").setDate(WHEN).addChange(new FileChange.Put("c", FileContent.of("c\n".getBytes(StandardCharsets.UTF_8)), null))
                .call())));
        l.add(new Op("tag", OperationKind.TAG, f -> unchecked(() -> f.hg.tag().setParent(new ParentSpec.Node(f.a)).setUser(USER)
                .setMessage("Added tag v1").setDate(WHEN).setNames(List.of("v1")).setTarget(f.base).call())));
        l.add(new Op("merge", OperationKind.MERGE, f -> unchecked(() -> f.hg.merge().setP1(f.a).setP2(f.b).setUser(USER).setMessage("m")
                .setDate(WHEN).call())));
        l.add(new Op("squash", OperationKind.SQUASH, f -> unchecked(() -> f.hg.squash().setP1(f.a).setP2(f.b).setUser(USER).setMessage("s")
                .setDate(WHEN).call())));
        l.add(new Op("graft", OperationKind.GRAFT, f -> unchecked(() -> f.hg.graft().setDestination(f.a).setSources(List.of(f.b)).call())));
        l.add(new Op("bookmark", OperationKind.BOOKMARK, f -> unchecked(() -> f.hg.bookmark().setName("x").setTarget(f.a).call())));
        l.add(new Op("phase", OperationKind.PHASE, f -> unchecked(() -> f.hg.phase().setRevisions(List.of(f.a)).setPhase(Phase.SECRET)
                .setForce(true).call())));
        l.add(new Op("rebuildFncache", OperationKind.REBUILD_FNCACHE, f -> unchecked(() -> f.hg.rebuildFncache().call())));
        l.add(new Op("recover", OperationKind.RECOVER, f -> unchecked(() -> f.hg.recover().call())));
        l.add(new Op("pull", OperationKind.PULL, f -> unchecked(() -> f.hg.pull().setSource(f.source.toString()).call())));
        l.add(new Op("unbundle", OperationKind.UNBUNDLE, f -> unchecked(() -> f.hg.unbundle().setSource(f.bundle).call())));
        return l;
    }

    @Test
    void everyWriteCommandCallsThePreTransactionHookOnceBeforeAnyLockHook() throws Exception {
        for (Op op : ops()) {
            try (Fixture f = new Fixture()) {
                Runnable run = op.prepare().apply(f);
                f.armed.set(true);
                run.run();
                assertThat(f.calls).as(op.name()).containsExactly(op.kind().name());
                assertThat(f.orderProblems).as(op.name()).isEmpty();
                assertThat(f.repo.resolve(".hg/hooklog")).as(op.name() + " 잠금 훅은 그 뒤에 돈다").exists();
                // like hg, local phase commands take only the repository lock, so they start with a single prelock (S03 H-26c)
                if (op.kind() == OperationKind.PHASE) {
                    assertThat(Files.readAllLines(f.repo.resolve(".hg/hooklog"))).as(op.name()).startsWith("prelock").doesNotContain("prewlock");
                } else {
                    assertThat(Files.readAllLines(f.repo.resolve(".hg/hooklog"))).as(op.name()).startsWith("prewlock", "prelock");
                }
            }
        }
    }

    @Test
    void rollbackCallsItToo() throws Exception {
        try (Fixture f = new Fixture()) {
            f.put("later");
            Files.deleteIfExists(f.repo.resolve(".hg/hooklog"));
            f.armed.set(true);
            f.hg.rollback().call();
            assertThat(f.calls).containsExactly("ROLLBACK");
            assertThat(f.orderProblems).isEmpty();
        }
    }

    @Test
    void aRefusalOpensNoLockHookNoTransactionAndLeavesTheRepositoryUntouched() throws Exception {
        for (Op op : ops()) {
            try (Fixture f = new Fixture()) {
                Runnable run = op.prepare().apply(f);
                String before = f.state();
                f.armed.set(true);
                f.reject.set(true);
                assertThatThrownBy(run::run).as(op.name()).isInstanceOfSatisfying(HgException.class,
                        e -> assertThat(e.kind()).as(op.name() + " " + e).isEqualTo(HgErrorKind.HOOK));
                assertThat(f.calls).as(op.name()).containsExactly(op.kind().name());
                assertThat(f.state()).as(op.name() + " 저장소 불변").isEqualTo(before);
                assertThat(f.repo.resolve(".hg/hooklog")).as(op.name() + " 잠금 훅, pretxnopen 없음").doesNotExist();
                assertThat(f.repo.resolve(".hg/store/journal")).as(op.name()).doesNotExist();
                assertThat(f.repo.resolve(".hg/wlock")).doesNotExist();
                assertThat(f.repo.resolve(".hg/store/lock")).doesNotExist();
            }
        }
    }

    @Test
    void anAbortReasonReachesTheCallerAndOtherExceptionsRefuseWithoutLeakingInternals() throws Exception {
        try (Fixture f = new Fixture()) {
            Runnable run = ops().get(0).prepare().apply(f);
            String before = f.state();
            f.armed.set(true);
            f.abort = new HgHookAbortException("maintenance window");
            assertThatThrownBy(run::run).isInstanceOfSatisfying(HgException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK);
                assertThat(e.getMessage()).contains("maintenance window");
            });
            f.abort = new IllegalStateException("secret internal detail /etc/passwd");
            assertThatThrownBy(run::run).isInstanceOfSatisfying(HgException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK);
                assertThat(e.getMessage()).doesNotContain("secret internal detail");
            });
            assertThat(f.state()).isEqualTo(before);
        }
    }

    @Test
    void withoutAnyRegisteredHookNothingChanges() throws Exception {
        Path work = SafeFiles.newTempDir("ptx0");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(OpenOptions.defaults().environment(
                HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call()) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call();
            assertThat(hg.tip().call()).isNotNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unused")
    private static void unusedImports(TransactionContext c) {}
}
