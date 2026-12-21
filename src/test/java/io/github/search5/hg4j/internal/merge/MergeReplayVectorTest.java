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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.merge.MergeLander.Mode;
import io.github.search5.hg4j.internal.merge.MergeLander.Result;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** S13 golden replay: applies the merge, squash and graft operations of each scene, in order, to a real repository (tree operations, the hooks family and hs-nonl scenes are skipped) and compares node, manifest, file revisions and phase with the golden values. */
class MergeReplayVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    /**
     * Scenes that still deviate from the golden values. There are none: rg-028 (when a directory is moved to the root, the golden hg writes the invalid path {@code /m3} into the manifest
     * and succeeds, whereas the server reports a {@code path} conflict as R-23 requires and never writes such a path; an intended difference) is asserted with that expectation by {@link #apply}.
     */
    private static final java.util.Set<String> KNOWN_UNSOLVED = java.util.Set.of();

    /**
     * [hg bug, not followed] S13 R-12a: when the side that renamed a file is ours and the new name exists on both sides, the golden hg silently drops the other side's edit to the original
     * without a conflict. The server reports a delete conflict. The entries below are all the operations, with their exact shape, that must therefore differ from the golden values (the test fails if any is missing or extra).
     */
    private static final List<String> KEPT_EDITS = List.of(
            "random-merge/r-090 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "random-merge/r-090 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            // the other side's change touched only the flag
            "copy-both/bd-mv-add-flag merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-add-flag merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-g-add-flag-mv graft: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "random-graft/rg-000 graft: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-mv-10 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-mv-01 merge: OK 기대, 결과 CONFLICT [Conflict[path=k, kind=DELETE]]",
            "copy-both/bd-mv-mv-11 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-mv-11 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-mv-11 merge: OK 기대, 결과 CONFLICT [Conflict[path=k, kind=DELETE]]",
            "copy-both/bd-mv-cp-10 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-cp-11 merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-g-add-reverted-mv graft: 충돌 [a, b]/[a] 기대 [b]/[]",
            "copy-both/bd-mv-add-changed merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-mv-add-changed merge: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]",
            "copy-both/bd-g-add-changed-mv graft: OK 기대, 결과 CONFLICT [Conflict[path=a, kind=DELETE]]");

    private static String graftName(OpenRepo repo, String h) throws java.io.IOException {
        if (h.startsWith("rev:")) {
            return HEX.formatHex(repo.state().revlog().node(Integer.parseInt(h.substring(4))));
        }
        return h.matches("[0-9a-f]{40}") ? h : ReplayRevsets.one(repo, h);
    }

    static MergeLander.Request request(Map<?, ?> args, Map<?, ?> exp, Map<?, ?> server) {
        MergeLander.Request q = new MergeLander.Request();
        String op = (String) args.get("op");
        q.includeSecret = true;
        q.unionHgsigs = server != null && server.containsKey("union");
        q.skipEmpty = server != null && server.containsKey("skip-empty");
        if (op.equals("merge")) {
            q.mode = Boolean.TRUE.equals(args.get("squash")) ? Mode.SQUASH : Mode.MERGE;
            q.p1Hex = (String) args.get("p1");
            q.p2Hex = (String) args.get("p2");
            q.allowAncestor = Boolean.TRUE.equals(args.get("allow"));
            q.user = args.containsKey("user") ? ((String) args.get("user")).getBytes(StandardCharsets.UTF_8) : "t <t@x>".getBytes(StandardCharsets.UTF_8);
            q.message = args.containsKey("msg") ? ((String) args.get("msg")).getBytes(StandardCharsets.UTF_8) : "m".getBytes(StandardCharsets.UTF_8);
            q.time = 0L;
            if (args.containsKey("date")) {
                String[] d = ((String) args.get("date")).split(" ");
                q.time = Long.parseLong(d[0]);
                q.tz = Integer.parseInt(d[1]);
            }
            if (args.containsKey("branch")) {
                q.branch = ((String) args.get("branch")).getBytes(StandardCharsets.UTF_8);
            }
        } else {
            q.mode = Mode.GRAFT;
            q.skipEmpty = q.skipEmpty || op.equals("wgraft");
            q.destHex = ((String) args.get("to")).matches("[0-9]+") ? "rev:" + args.get("to") : (String) args.get("to");
            List<String> revs = new ArrayList<>();
            for (Object o : (List<?>) args.get("revs")) {
                if (!((String) o).startsWith("$") && !((String) o).matches("[0-9a-f]{40}") && ((String) o).matches("[0-9]+")) {
                    revs.add("rev:" + o);
                } else if (((String) o).startsWith("$")) {
                    for (Object r : (List<?>) exp.get("revs")) {
                        revs.add((String) r);
                    }
                } else {
                    revs.add((String) o);
                }
            }
            q.sourceHexes = revs;
            q.baseHex = args.get("base") == null ? null : ((String) args.get("base")).matches("[0-9]+") ? "rev:" + args.get("base") : (String) args.get("base");
            q.logNote = Boolean.TRUE.equals(args.get("log"));
            if (args.containsKey("user")) {
                q.user = ((String) args.get("user")).getBytes(StandardCharsets.UTF_8);
            }
            if (args.containsKey("date")) {
                String[] d = ((String) args.get("date")).split(" ");
                q.time = Long.parseLong(d[0]);
                q.tz = Integer.parseInt(d[1]);
            }
        }
        return q;
    }

    /** Applies one operation; returns the reason if the result differs from the golden values, or null if it matches. */
    static String apply(OpenRepo repo, Map<?, ?> op, Map<Object, Object> server) throws Exception {
        Map<?, ?> args = (Map<?, ?>) op.get("args");
        Map<?, ?> exp = (Map<?, ?>) op.get("expected");
        String status = (String) exp.get("status");
        MergeLander.Request q = request(args, exp, server);
        // The golden graft arguments are revset expressions and names from the hg command line. The library accepts only nodes (S11 D-1), so the test tool first resolves them
        // with the S11 name resolution (Query.resolve) and the small expression resolver (ReplayRevsets).
        boolean nullDest = false;
        try {
            List<String> fixed = new ArrayList<>();
            for (String h : q.sourceHexes) {
                if (h.startsWith("rev:")) {
                    fixed.add(HEX.formatHex(repo.state().revlog().node(Integer.parseInt(h.substring(4)))));
                } else if (h.matches("[0-9a-f]{40}")) {
                    fixed.add(h);
                } else {
                    fixed.addAll(ReplayRevsets.eval(repo, h));
                }
            }
            q.sourceHexes = fixed;
            if (q.mode == Mode.GRAFT) {
                q.destHex = graftName(repo, q.destHex);
                nullDest = q.destHex.matches("0{40}");
                if (q.baseHex != null) {
                    q.baseHex = graftName(repo, q.baseHex);
                }
            }
        } catch (io.github.search5.hg4j.internal.query.QueryException e) {
            return status.equals("ABORT") ? null : "이름 해석 거절 " + e.getMessage() + " 기대 " + status;
        }
        if (nullDest && status.equals("OK")) {
            // S13 O-1 (intended difference): the golden hg grafts onto null, but the server rejects a null node as unknown.
            try {
                MergeLander.run(repo, q);
            } catch (MergeModel.Refused e) {
                return e.kind() == io.github.search5.hg4j.errors.HgErrorKind.UNKNOWN ? null : "null 목적지가 unknown 이 아닌 " + e.kind() + " 로 거절됨";
            }
            return "null 목적지 graft 가 거절되지 않음";
        }
        Result r;
        Object serverConflict = server == null ? null : server.get("conflict");
        try {
            r = MergeLander.run(repo, q);
            if (q.mode == Mode.MERGE && args.get("msg") != null && ((String) args.get("msg")).isBlank()) {
                // spec C-1, D-10 (intended difference): the golden hg accepts a merge with a whitespace-only description, but the server must reject it as a message error
                return "공백만인 설명 병합이 거절되지 않음(결과 " + r.status + ")";
            }
            if (serverConflict != null && q.mode == Mode.MERGE && r.status != MergeLander.Status.NOCHANGE) {
                // server expectation (L-6, L-7): hg keeps this side, but the server reports a large conflict
                TreeSet<String> got = new TreeSet<>();
                for (MergeModel.Conflict c : r.conflicts) {
                    if (c.kind() == MergeModel.Kind.LARGE) {
                        got.add(c.path());
                    }
                }
                TreeSet<String> want = new TreeSet<>();
                for (Object o : (List<?>) serverConflict) {
                    want.add((String) o);
                }
                if (r.status == MergeLander.Status.CONFLICT && got.equals(want)) {
                    server.remove("conflict");
                    server.put("seen", true);
                    return null;
                }
            }
            if (server != null && server.containsKey("seen") && r.status == MergeLander.Status.CONFLICT) {
                return null; // an operation after the server reported a large conflict differs from hg's result (this side kept)
            }
        } catch (MergeModel.Refused e) {
            if (e.kind() == io.github.search5.hg4j.errors.HgErrorKind.MESSAGE && args.get("msg") != null && ((String) args.get("msg")).isBlank()) {
                return null; // rejected as spec C-1 requires (the golden hg accepts a whitespace-only description: reported)
            }
            return status.equals("ABORT") ? null : "거절 " + e.kind() + " " + e.getMessage() + " 기대 " + status;
        }
        if (status.equals("OK") && illegalPathExpected(exp)) {
            // spec R-23, D-3 (intended difference): the golden hg writes an invalid path such as `/m3` into the manifest and succeeds, but the server reports a path conflict and writes nothing
            return r.status == MergeLander.Status.CONFLICT && !r.conflicts.isEmpty()
                    && r.conflicts.stream().allMatch(c -> c.kind() == MergeModel.Kind.PATH && c.path().startsWith("/"))
                            ? null : "잘못된 경로(/ 로 시작) 기대의 path 충돌이 아님: " + r.status + " " + r.conflicts;
        }
        switch (status) {
            case "ABORT":
                if (r.status == MergeLander.Status.CONFLICT && r.conflicts.stream().anyMatch(c -> c.kind() == MergeModel.Kind.PATH)) {
                    return null;
                }
                if (r.status == MergeLander.Status.NOCHANGE && "nothing changed".equals(exp.get("error"))) {
                    return null;
                }
                return "ABORT 기대: " + exp.get("error") + " " + (exp.get("output") == null ? "" : new String(S13Golden.b64(exp.get("output")), StandardCharsets.UTF_8));
            case "CONFLICT": {
                if (r.status != MergeLander.Status.CONFLICT) {
                    return "충돌 기대, 결과 " + r.status;
                }
                TreeSet<String> got = new TreeSet<>();
                TreeSet<String> del = new TreeSet<>();
                for (MergeModel.Conflict c : r.conflicts) {
                    got.add(c.path());
                    if (c.kind() == MergeModel.Kind.DELETE) {
                        del.add(c.path());
                    }
                }
                TreeSet<String> want = new TreeSet<>();
                for (Object o : (List<?>) exp.get("conflicts")) {
                    want.add(S13Golden.lat(S13Golden.b64(o)));
                }
                TreeSet<String> wantDel = new TreeSet<>();
                for (Object o : (List<?>) exp.get("changeDelete")) {
                    wantDel.add(S13Golden.lat(S13Golden.b64(o)));
                }
                if (!got.equals(want) || !del.equals(wantDel)) {
                    return "충돌 " + got + "/" + del + " 기대 " + want + "/" + wantDel;
                }
                return null;
            }
            case "SKIPPED":
                return r.status == MergeLander.Status.NOCHANGE ? skipCheck(r, exp) : "건너뜀 기대, 결과 " + r.status;
            default:
                break;
        }
        if (r.status != MergeLander.Status.CREATED) {
            if (r.status == MergeLander.Status.NOCHANGE && exp.get("new") != null && ((List<?>) exp.get("new")).isEmpty()) {
                return null;
            }
            return "OK 기대, 결과 " + r.status + " " + r.conflicts;
        }
        String sk = skipCheck(r, exp);
        if (sk != null) {
            return sk;
        }
        List<?> news = (List<?>) exp.get("new");
        if (news.size() != r.steps.size()) {
            return "새 changeset 수 " + r.steps.size() + " 기대 " + news.size();
        }
        RepoState st = RepoState.of(repo);
        for (int i = 0; i < news.size(); i++) {
            Map<?, ?> n = (Map<?, ?>) news.get(i);
            String want = (String) n.get("node");
            String got = r.steps.get(i).nodeHex();
            if (!want.equals(got)) {
                return "node " + got + " 기대 " + want + " 진단: " + diagnose(st, got, n);
            }
        }
        Map<?, ?> phases = (Map<?, ?>) exp.get("phases");
        if (phases != null) {
            for (Map.Entry<?, ?> e : phases.entrySet()) {
                int rev = st.revlog().find(HEX.parseHex((String) e.getKey()));
                if (rev < 0) {
                    return "phase 대상 없음 " + e.getKey() + " 개정 수 " + st.revlog().count() + " 단계 " + r.steps + " 쓰기 " + r.written;
                }
                String got = st.phases()[rev] == 0 ? "public" : st.phases()[rev] == 1 ? "draft" : "secret";
                if (!got.equals(e.getValue())) {
                    return "phase " + e.getKey().toString().substring(0, 8) + " " + got + " 기대 " + e.getValue();
                }
            }
        }
        return null;
    }

    /** Whether the golden new manifest contains a path starting with `/` (an invalid path written by hg, R-23). */
    private static boolean illegalPathExpected(Map<?, ?> exp) {
        if (!(exp.get("new") instanceof List<?> news)) {
            return false;
        }
        for (Object n : news) {
            if (n instanceof Map<?, ?> m && m.get("manifest") instanceof Map<?, ?> man) {
                for (Object k : man.keySet()) {
                    if (S13Golden.lat(S13Golden.b64(k)).startsWith("/")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String skipCheck(Result r, Map<?, ?> exp) {
        Object sk = exp.get("skipped");
        if (!(sk instanceof Map<?, ?> m)) {
            return null;
        }
        TreeSet<String> want = new TreeSet<>();
        for (Object k : m.keySet()) {
            want.add((String) k);
        }
        TreeSet<String> got = new TreeSet<>();
        for (MergeLander.Skipped x : r.skipped) {
            got.add(x.sourceHex());
        }
        return want.equals(got) ? null : "건너뜀 " + got + " 기대 " + want;
    }

    /** Where a differing node differs: compares the manifest and file-revision parents of the changeset we created with the golden values. */
    private static String diagnose(RepoState st, String ourNode, Map<?, ?> n) {
        try {
            int rev = st.revlog().find(HEX.parseHex(ourNode));
            if (rev < 0) {
                return "(우리 changeset 이 저장되지 않음: 미리 보기)";
            }
            Files f = new Files(st, LfsObjectAccess.local(st.repo().lfsObjectsDir()));
            TreeMap<String, MergeModel.Ent> got = f.manifest(rev);
            StringBuilder sb = new StringBuilder();
            Map<?, ?> man = (Map<?, ?>) n.get("manifest");
            for (Map.Entry<?, ?> e : man.entrySet()) {
                String path = S13Golden.lat(S13Golden.b64(e.getKey()));
                List<?> v = (List<?>) e.getValue();
                MergeModel.Ent g = got.get(path);
                if (g == null) {
                    sb.append(" 없음:").append(path);
                } else if (!g.node().equals(v.get(0)) || !g.flag().equals(v.get(1))) {
                    sb.append(" 다름:").append(path).append(' ').append(g.node(), 0, 8).append(g.flag()).append("!=").append(((String) v.get(0)).substring(0, 8)).append(v.get(1));
                }
            }
            for (String p : got.keySet()) {
                if (!man.containsKey(java.util.Base64.getEncoder().encodeToString(Files.bytes(p)))) {
                    sb.append(" 남음:").append(p);
                }
            }
            Map<?, ?> fl = (Map<?, ?>) n.get("files");
            for (Map.Entry<?, ?> e : fl.entrySet()) {
                String path = S13Golden.lat(S13Golden.b64(e.getKey()));
                Map<?, ?> info = (Map<?, ?>) e.getValue();
                MergeModel.Ent g = got.get(path);
                if (g == null) {
                    continue;
                }
                String[] par = f.parents(path, g.node());
                List<?> wantPar = (List<?>) info.get("parents");
                String w1 = ((String) wantPar.get(0)).matches("0+") ? null : (String) wantPar.get(0);
                String w2 = ((String) wantPar.get(1)).matches("0+") ? null : (String) wantPar.get(1);
                if (!java.util.Objects.equals(par[0], w1) || !java.util.Objects.equals(par[1], w2)) {
                    sb.append(" 부모:").append(path).append(' ').append(par[0] == null ? "-" : par[0].substring(0, 8)).append(',')
                            .append(par[1] == null ? "-" : par[1].substring(0, 8)).append("!=").append(w1 == null ? "-" : w1.substring(0, 8)).append(',')
                            .append(w2 == null ? "-" : w2.substring(0, 8));
                }
            }
            ChangesetText.diff(sb, st, rev, n);
            return sb.toString();
        } catch (Exception e) {
            return "진단 실패 " + e;
        }
    }

    @Test
    void goldenReplay() throws Exception {
        List<String> bad = new ArrayList<>();
        Map<String, int[]> fam = new TreeMap<>();
        int skippedScenes = 0;
        String only = System.getenv("S13_ONLY");
        for (S13Golden.Scene s : S13Golden.scenes()) {
            if (only != null && !s.id().contains(only)) {
                continue;
            }
            if (s.family().equals("hooks") || s.id().equals("hs-nonl")) {
                skippedScenes++;
                continue;
            }
            OpenRepo repo;
            try {
                repo = S13Golden.open(s);
            } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
                skippedScenes++;
                continue;
            }
            Map<Object, Object> serverState = s.raw().get("server") == null ? null : new java.util.HashMap<Object, Object>((Map<?, ?>) s.raw().get("server"));
            for (Map<?, ?> op : s.ops()) {
                Map<?, ?> args = (Map<?, ?>) op.get("args");
                String kind = (String) args.get("op");
                if (kind.equals("tree")) {
                    continue;
                }
                int[] c = fam.computeIfAbsent(s.family(), k -> new int[2]);
                c[0]++;
                String err;
                try {
                    if (args.containsKey("branch")) {
                        // the golden values were recorded from a fresh repository per operation: a branch left by an earlier operation would make the same name be rejected (C-15)
                        repo = S13Golden.open(s);
                    }
                    err = apply(repo, op, serverState);
                } catch (Throwable e) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    err = "예외 " + sw.toString().lines().limit(6).reduce((a, b) -> a + " | " + b.trim()).orElse("");
                }
                if (err != null) {
                    c[1]++;
                    bad.add(s.family() + "/" + s.id() + " " + kind + ": " + err);
                }
            }
        }
        StringBuilder sum = new StringBuilder();
        int[] tot = new int[2];
        fam.forEach((k, v) -> sum.append(k).append('=').append(v[0]).append('/').append(v[1]).append(' '));
        for (int[] v : fam.values()) {
            tot[0] += v[0];
            tot[1] += v[1];
        }
        java.nio.file.Files.writeString(java.nio.file.Path.of("build/s13-merge.txt"),
                "병합/graft 연산 " + tot[0] + " 실패 " + tot[1] + " 건너뛴 장면 " + skippedScenes + " 계열별(전체, 실패) " + sum + "\n" + String.join("\n", bad));
        List<String> unexpected = new ArrayList<>();
        for (String b : bad) {
            if (KNOWN_UNSOLVED.stream().noneMatch(k -> b.startsWith(k + " "))) {
                unexpected.add(b);
            }
        }
        if (only == null) {
            for (String kept : KEPT_EDITS) {
                assertThat(unexpected.remove(kept)).as("R-12a 의 delete 충돌이 나야 하는 연산: %s", kept).isTrue();
            }
        }
        assertThat(unexpected).as("기록된 미완(KNOWN_UNSOLVED) 밖의 실패 %d / %d", unexpected.size(), tot[0]).isEmpty();
    }
}
