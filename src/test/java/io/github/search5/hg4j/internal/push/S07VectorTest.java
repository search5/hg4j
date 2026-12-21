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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.push.S07Replay.Canon;
import io.github.search5.hg4j.internal.push.S07Replay.Got;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Replays the S07 reference vectors (278 scenes, 297 steps) as push-semantics requests and judges them by the rules of spec
 * section 18 (same, error, reject, nochange, record). Where a real hg and this server intentionally differ (the D entries of
 * section 15), the vector's {@code reject} marker decides. Requires a real hg executable ({@code S07Replay.HG}); skipped without
 * it. Environment variables narrow the run: {@code S07_ONLY=name-fragment} for a single scene and {@code S07_GROUP=bm,check}
 * for named groups.
 */
@Order(3)
@Tag("slow") // replaying the vectors takes minutes, so the slowTest task gathers such classes and runs them in parallel (BUILD.md)
class S07VectorTest {
    /**
     * Scenes that intentionally deviate from the vector (spec R-114a: a bookmarks part that points at a hidden changeset is
     * rejected). The vector's expectation records what hg did, so these are judged as a rejection with the repository unchanged.
     */
    private static final Set<String> FORCE_REJECT = Set.of("bm-rev-hidden-obsolete-part");
    /** Scenes that cannot be replayed, with the reason (the held list). */
    private static final Map<String, String> HELD = Map.of();

    @Test
    void scenariosMatchTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S07", "repos.tar.xz");
        String only = System.getenv("S07_ONLY");
        String group = System.getenv("S07_GROUP");
        List<String> failures = new ArrayList<>();
        List<String> held = new ArrayList<>();
        int total = 0;
        int passed = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (only != null && !name.contains(only)) {
                continue;
            }
            if (group != null && !List.of(group.split(",")).contains(name.split("-")[0])) {
                continue;
            }
            if (HELD.containsKey(name)) {
                held.add(name + ": " + HELD.get(name));
                continue;
            }
            Path work = SafeFiles.newTempDir("s07-");
            try {
                List<String> bad = scenario(sc, repos, work);
                int n = Math.max(1, Json.list(sc.get("steps")).size());
                total += n;
                if (bad.isEmpty()) {
                    passed += n;
                } else {
                    passed += n - bad.size();
                    for (String b : bad) {
                        failures.add(name + " " + b);
                    }
                }
            } catch (Throwable t) {
                total++;
                failures.add(name + ": 예외 " + t + " " + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : ""));
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S07 장면(단계): " + passed + " / " + total + ", 보류 " + held.size());
        // S10 B-57: unlike hg, a bookmark name that could be read as a revision is refused, so exactly these five scenes fail on purpose
        List<String> refusedNames = failures.stream().filter(f -> f.startsWith("bm-name-") && f.contains("invalid bookmark name")).toList();
        assertThat(refusedNames).hasSize(5);
        failures.removeAll(refusedNames);
        held.forEach(h -> System.out.println("  HELD " + h));
        failures.forEach(f -> System.out.println("  FAIL " + (f.length() > 900 ? f.substring(0, 900) : f)));
        assertThat(failures).as("실패한 단계").isEmpty();
    }

    /** Prepares a copy of the scene's repository with its configuration and files, and returns its path (also used by the two-process test S07TwoProcessTest). */
    static Path prepare(Map<String, Object> sc, RepoBundle repos, Path work) throws Exception {
        Path copy = repos.freshCopy(Json.str(sc.get("repo")));
        Path repo = work.resolve("r");
        Files.move(copy.resolve(Json.str(sc.get("repo"))), repo);
        Files.writeString(repo.resolve(".hg/hgrc"), "\n" + Json.str(sc.get("hgrc")), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        if (sc.get("files") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                Path p = repo.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                if (e.getValue() == null) {
                    Files.createSymbolicLink(p, Path.of("otherhost/1:1"));
                } else {
                    Files.writeString(p, Json.str(e.getValue()), StandardCharsets.UTF_8);
                }
            }
        }
        return repo;
    }

    private static List<String> scenario(Map<String, Object> sc, RepoBundle repos, Path work) throws Exception {
        String name = Json.str(sc.get("name"));
        Path repo = prepare(sc, repos, work);
        List<String> bad = new ArrayList<>();
        OpenRepo open = S07Replay.open(repo);
        PushReceiver receiver = new PushReceiver(open, new PushPolicy());
        List<Object> steps = Json.list(sc.get("steps"));
        if (sc.get("parallel") != null) {
            return parallel(sc, repo, steps, receiver);
        }
        Map<String, Object> prevBefore = null;
        Map<String, Object> cur = S07Replay.state(repo);
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = Json.map(steps.get(i));
            if (Json.str(step.get("expect")).equals("record")) {
                continue;
            }
            Map<String, Object> before = cur;
            Got got = S07Replay.call(receiver, step);
            Map<String, Object> after = S07Replay.state(repo);
            cur = after;
            String msg = check(name, step, repo, before, got, after);
            if (!msg.isEmpty()) {
                bad.add("단계 " + i + ": " + msg);
            }
            if (!(before.get("log").equals(after.get("log")) && before.get("bookmarks").equals(after.get("bookmarks"))
                    && before.get("obsmarkers").equals(after.get("obsmarkers")))) {
                prevBefore = before;
            } else {
                prevBefore = null;
            }
        }
        if (prevBefore != null && !Boolean.FALSE.equals(sc.get("rollback"))) {
            String msg = rollbackCheck(repo, prevBefore, work);
            if (!msg.isEmpty()) {
                bad.add("rollback: " + msg);
            }
        }
        return bad;
    }

    private static String check(String name, Map<String, Object> step, Path repo, Map<String, Object> before, Got got,
            Map<String, Object> now) throws Exception {
        String cmd = Json.str(step.get("cmd"));
        Canon c = S07Replay.canon(got.kind(), got.data(), repo);
        String exp = Json.str(step.get("expect"));
        if (step.get("forbid") != null) {
            String all = new String(got.data(), StandardCharsets.ISO_8859_1);
            for (Object w : Json.list(step.get("forbid"))) {
                if (all.contains(Json.str(w))) {
                    return "응답에 있으면 안 되는 글 " + Json.str(w);
                }
            }
        }
        if (FORCE_REJECT.contains(name)) {
            exp = "reject";
        }
        if (exp.equals("nochange")) {
            return S07Replay.stateDiff(before, now, S07Replay.STATE_KEYS);
        }
        if (exp.equals("same") && Json.str(step.get("kind")).equals("fail")) {
            exp = "error";
        }
        if (exp.equals("reject") || exp.equals("error")) {
            if (!S07Replay.isRejected(got.kind(), c, cmd)) {
                return "거절되어야 한다: " + got.kind() + " " + S07Replay.cut(new String(got.data(), StandardCharsets.UTF_8));
            }
            return S07Replay.stateDiff(before, now, S07Replay.STATE_KEYS);
        }
        String wantKind = Json.str(step.get("kind"));
        if (!got.kind().equals(wantKind)) {
            return "종류: want " + wantKind + " got " + got.kind() + " " + S07Replay.cut(new String(got.data(), StandardCharsets.UTF_8));
        }
        Canon want = S07Replay.wanted(step, repo);
        boolean refused = S07Replay.isRejected(wantKind, want, cmd);
        if (wantKind.equals("rawstream")) {
            if (!want.parts().equals(c.parts())) {
                return "parts: want " + S07Replay.cut(want.parts()) + " got " + S07Replay.cut(c.parts());
            }
            if (!refused && !want.output().equals(c.output())) {
                return "output: want " + S07Replay.cut(want.output()) + " got " + S07Replay.cut(c.output());
            }
        } else if (wantKind.equals("push")) {
            if (!want.ret().equals(c.ret())) {
                return "ret: want " + want.ret() + " got " + c.ret() + " " + S07Replay.cut(c.output());
            }
            if (!refused && !want.output().equals(c.output())) {
                return "output: want " + S07Replay.cut(want.output()) + " got " + S07Replay.cut(c.output());
            }
        } else if (!java.util.Objects.equals(want.text(), c.text())) {
            return "reply: want " + S07Replay.cut(want.text()) + " got " + S07Replay.cut(c.text());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> wantState = (Map<String, Object>) step.get("state");
        return S07Replay.stateDiff(wantState, now, S07Replay.STATE_KEYS);
    }

    private static String rollbackCheck(Path repo, Map<String, Object> before, Path work) throws Exception {
        Path d = SafeFiles.newTempDir("s07-rb-");
        try {
            Path copy = d.resolve("r");
            copyTree(repo, copy);
            S07Replay.Run rb = S07Replay.hg(d, S07Replay.hgR(copy, "--config", "ui.rollback=true", "rollback", "--force"));
            if (rb.rc() != 0) {
                return "hg rollback 실패 " + S07Replay.cut(rb.out());
            }
            Map<String, Object> got = S07Replay.state(copy);
            return S07Replay.stateDiff(before, got, "log", "bookmarks", "obsmarkers", "verify", "journal");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }

    static void copyTree(Path src, Path dst) throws IOException {
        try (var s = Files.walk(src)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = dst.resolve(src.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(t, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }
    }

    /** Overlapping pushes: the first request stays inside a hook for 3 seconds (gated by .hg/gate) while a second one runs; both are threads of the same JVM. */
    private static List<String> parallel(Map<String, Object> sc, Path repo, List<Object> steps, PushReceiver receiver)
            throws Exception {
        Map<String, Object> first = Json.map(steps.get(0));
        Map<String, Object> second = Json.map(steps.get(1));
        Path gate = repo.resolve(".hg/gate");
        Files.createFile(gate);
        AtomicReference<Got> g0 = new AtomicReference<>();
        AtomicReference<Got> g1 = new AtomicReference<>();
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread a = new Thread(() -> run(receiver, first, g0, err));
        a.start();
        for (int i = 0; i < 600 && !Files.exists(repo.resolve(".hg/gate.inside")) && a.isAlive(); i++) {
            Thread.sleep(50);
        }
        Thread b = new Thread(() -> run(receiver, second, g1, err));
        b.start();
        a.join(120_000);
        b.join(120_000);
        if (err.get() != null) {
            return new ArrayList<>(List.of("예외 " + err.get()));
        }
        return parallelVerdict(first, second, g0.get(), g1.get(), repo);
    }

    /** Verdict for two overlapping requests (spec section 18): the first must succeed, the second is rejected exactly when the vector says so and succeeds otherwise, and the final state equals the vector's. */
    static List<String> parallelVerdict(Map<String, Object> first, Map<String, Object> second, Got first0, Got second0, Path repo)
            throws Exception {
        AtomicReference<Got> g0 = new AtomicReference<>(first0);
        AtomicReference<Got> g1 = new AtomicReference<>(second0);
        List<String> bad = new ArrayList<>();
        boolean late = Json.str(second.get("expect")).equals("reject")
                || S07Replay.isRejected(Json.str(second.get("kind")), S07Replay.wanted(second, repo), "unbundle");
        boolean r1 = S07Replay.isRejected(g1.get().kind(), S07Replay.canon(g1.get().kind(), g1.get().data(), repo), "unbundle");
        if (r1 != late) {
            bad.add("둘째 요청은 " + (late ? "" : "거절되면 안 된다: ") + g1.get().kind() + " "
                    + S07Replay.cut(new String(g1.get().data(), StandardCharsets.UTF_8)));
        }
        if (S07Replay.isRejected(g0.get().kind(), S07Replay.canon(g0.get().kind(), g0.get().data(), repo), "unbundle")) {
            bad.add("첫 요청이 거절됨");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> want = (Map<String, Object>) first.get("state");
        String d = S07Replay.stateDiff(want, S07Replay.state(repo), S07Replay.STATE_KEYS);
        if (!d.isEmpty()) {
            bad.add(d);
        }
        return bad;
    }

    private static void run(PushReceiver r, Map<String, Object> step, AtomicReference<Got> out, AtomicReference<Throwable> err) {
        try {
            out.set(S07Replay.call(r, step));
        } catch (Throwable t) {
            err.set(t);
        }
    }
}
