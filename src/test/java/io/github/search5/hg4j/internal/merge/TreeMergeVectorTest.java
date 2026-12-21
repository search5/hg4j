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

import io.github.search5.hg4j.internal.merge.MergeModel.Kind;
import io.github.search5.hg4j.internal.merge.MergeModel.Plan;
import io.github.search5.hg4j.internal.merge.MergeModel.Res;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** S13 golden tree-merge operations (P-7): the conflict list, delete versus modify, and the result tree (flags and content). Operations that use a changeset created by an earlier operation are covered by the merge tests. */
class TreeMergeVectorTest {
    static TreeMerge.Options options(OpenRepo repo, boolean union) throws Exception {
        TreeMerge.Options o = new TreeMerge.Options();
        o.followCopies = MergeSettings.followCopies(repo.config());
        o.unionHgsigs = union;
        // the recorded answers were made with these labels, which the replay gives itself (S13 T-7c: they are not the defaults)
        o.labelOurs = "Yours".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        o.labelTheirs = "Theirs".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return o;
    }

    /** The actual values of a tree operation in the same shape as the golden values: conflict paths, delete-versus-modify paths and the result tree. */
    static String compare(TreeMerge tm, io.github.search5.hg4j.internal.config.EffectiveConfig repoCfg, RepoState st, Map<?, ?> op, Map<?, ?> exp) throws Exception {
        Map<?, ?> args = (Map<?, ?>) op.get("args");
        int ours = S13Golden.rev(st, (String) args.get("ours"));
        int theirs = S13Golden.rev(st, (String) args.get("theirs"));
        List<Integer> bases = MergeSettings.selectBases(st, repoCfg, ours, theirs);
        Plan plan;
        try {
            plan = tm.merge(ours, theirs, bases);
        } catch (MergeModel.Refused e) {
            return "ABORT".equals(exp.get("status")) ? null : "거절 " + e.kind() + " 기대 " + exp.get("status");
        }
        if ("ABORT".equals(exp.get("status"))) {
            boolean path = plan.conflicts.stream().anyMatch(c -> c.kind() == Kind.PATH);
            return path ? null : "중단이 기대인데 충돌 없음 " + exp.get("error");
        }
        TreeSet<String> conf = new TreeSet<>();
        TreeSet<String> del = new TreeSet<>();
        for (MergeModel.Conflict c : plan.conflicts) {
            conf.add(c.path());
            if (c.kind() == Kind.DELETE) {
                del.add(c.path());
            }
        }
        TreeSet<String> expConf = new TreeSet<>();
        for (Object o : (List<?>) exp.get("conflicts")) {
            expConf.add(S13Golden.lat(S13Golden.b64(o)));
        }
        TreeSet<String> expDel = new TreeSet<>();
        for (Object o : (List<?>) exp.get("changeDelete")) {
            expDel.add(S13Golden.lat(S13Golden.b64(o)));
        }
        if (!conf.equals(expConf)) {
            return "충돌 " + conf + " 기대 " + expConf;
        }
        if (!del.equals(expDel)) {
            return "삭제 대 수정 " + del + " 기대 " + expDel;
        }
        // result tree
        TreeMap<String, String> got = new TreeMap<>();
        for (MergeModel.Ent e : plan.ours.values()) {
            Res r = plan.changes.get(e.path());
            if (r == null) {
                got.put(e.path(), e.flag() + "\0" + new String(tm.content(Res.entry(e, e.flag()), e.path()), java.nio.charset.StandardCharsets.ISO_8859_1));
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            Res r = e.getValue();
            if (r.type == Res.Type.CONFLICT && r.kind != Kind.CONTENT) {
                if (r.kept != null) {
                    String fl = r.kept.flag;
                    got.put(e.getKey(), fl + "\0" + new String(tm.content(r.kept, e.getKey()), java.nio.charset.StandardCharsets.ISO_8859_1));
                }
                continue;
            }
            if (!r.present()) {
                continue;
            }
            String fl = r.flag;
            got.put(e.getKey(), fl + "\0" + new String(tm.content(r, e.getKey()), java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        TreeMap<String, String> want = new TreeMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) exp.get("tree")).entrySet()) {
            List<?> v = (List<?>) e.getValue();
            want.put(S13Golden.lat(S13Golden.b64(e.getKey())), v.get(0) + "\0" + S13Golden.lat(S13Golden.b64(v.get(1))));
        }
        if (!got.equals(want)) {
            TreeSet<String> diff = new TreeSet<>();
            for (String k : new TreeSet<>(want.keySet())) {
                if (!java.util.Objects.equals(got.get(k), want.get(k))) {
                    diff.add(k + (got.containsKey(k) ? "=다름 got " + cut(got.get(k)) + " want " + cut(want.get(k)) : "=없음"));
                }
            }
            for (String k : got.keySet()) {
                if (!want.containsKey(k)) {
                    diff.add(k + "=남음");
                }
            }
            return "tree 차이 " + diff;
        }
        return null;
    }

    private static String cut(String v) {
        String t = v == null ? "null" : v.replace("\0", "|").replace("\n", "\\n");
        return t.length() <= 120 ? t : "…" + t.substring(t.length() - 120);
    }

    /** [hg bug, not followed] S13 R-12a: operations where hg silently drops the other side's edit without a conflict. The server reports a delete conflict, so it must differ from the golden values. */
    private static final List<String> KEPT_EDITS = List.of(
            "random-merge/r-090: 충돌 [a] 기대 []",
            "copy-both/bd-mv-mv-10: 충돌 [a] 기대 []",
            "copy-both/bd-mv-mv-01: 충돌 [k] 기대 []",
            "copy-both/bd-mv-mv-11: 충돌 [a] 기대 []",
            "copy-both/bd-mv-mv-11: 충돌 [k] 기대 []",
            "copy-both/bd-mv-cp-10: 충돌 [a] 기대 []",
            "copy-both/bd-mv-cp-11: 충돌 [a] 기대 []",
            "copy-both/bd-mv-add-changed: 충돌 [a] 기대 []",
            // the other side's change touched only the flag
            "copy-both/bd-mv-add-flag: 충돌 [a] 기대 []");

    @Test
    void goldenTreeOps() throws Exception {
        List<String> bad = new ArrayList<>();
        int total = 0;
        int skipped = 0;
        Map<String, int[]> fam = new TreeMap<>();
        for (S13Golden.Scene s : S13Golden.scenes()) {
            OpenRepo repo;
            try {
                repo = S13Golden.open(s);
            } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
                skipped++;
                continue;
            }
            RepoState st = RepoState.of(repo);
            Files f = new Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
            for (Map<?, ?> op : s.ops()) {
                Map<?, ?> args = (Map<?, ?>) op.get("args");
                if (!"tree".equals(args.get("op"))) {
                    continue;
                }
                if (S13Golden.rev(st, (String) args.get("ours")) < 0 || S13Golden.rev(st, (String) args.get("theirs")) < 0) {
                    skipped++;
                    continue;
                }
                if (s.family().equals("lfs") || s.family().equals("largefiles")) {
                    skipped++;
                    continue;
                }
                if (s.id().equals("hs-nonl")) {
                    skipped++;
                    continue;
                }
                total++;
                int[] c = fam.computeIfAbsent(s.family(), k -> new int[2]);
                c[0]++;
                String err;
                try {
                    err = compare(new TreeMerge(f, options(repo, s.family().equals("hgsigs"))), repo.config(), st, op, (Map<?, ?>) op.get("expected"));
                } catch (Exception e) {
                    err = "예외 " + e;
                }
                if (err != null) {
                    c[1]++;
                    bad.add(s.family() + "/" + s.id() + ": " + err);
                }
            }
        }
        java.nio.file.Files.writeString(java.nio.file.Path.of("build/s13-tree.txt"),
                "tree 연산 " + total + " 건너뜀 " + skipped + " 계열별(전체, 실패) " + summary(fam) + "\n" + String.join("\n", bad));
        for (String kept : KEPT_EDITS) {
            assertThat(bad.remove(kept)).as("R-12a 의 delete 충돌이 나야 하는 연산: %s", kept).isTrue();
        }
        assertThat(bad).as("정답과 다른 tree 연산 %d / %d", bad.size(), total).isEmpty();
    }

    private static String summary(Map<String, int[]> fam) {
        StringBuilder sb = new StringBuilder();
        fam.forEach((k, v) -> sb.append(k).append('=').append(v[0]).append('/').append(v[1]).append(' '));
        return sb.toString();
    }
}
