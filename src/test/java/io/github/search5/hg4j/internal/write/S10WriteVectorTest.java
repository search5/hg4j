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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Rollback;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 정답 {@code write.json.xz}(150장면): phase 이동, bookmark 놓기, 지우기, 이름 바꾸기, rollback. 재생기(replay.py)의 규칙을 따른다:
 * 한 장면은 첫 실패에서 멈추고, marker 더하기 단계는 정답이 보인 obsstore 바이트를 시험이 놓고 뒤 단계를 이어 재생하며 wire pushkey 단계도 재생한다. 되돌릴 마지막 트랜잭션이 marker 더하기이면 rollback 단계에서 장면을 끝낸다.
 * 쓰기 뒤 {@code bookmarks}, {@code bookmarks.current}, {@code obsstore} 는 바이트, {@code phaseroots} 는 바이트가 다르면 유효 phase 로 비교한다.
 */
class S10WriteVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    private static byte[] read(Path p) throws IOException {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(p) : null;
    }

    private static String hex(byte[] b) {
        return b == null ? null : HEX.formatHex(b);
    }

    private static boolean sameBookmarks(String got, String want) {
        return java.util.Objects.equals(got, want) || (got == null || got.isEmpty()) && (want == null || want.isEmpty());
    }

    /** 단계 뒤의 상태를 비교한다. 어긋나면 글, 맞으면 null. */
    static String compareState(Path repo, String name, Map<?, ?> want) throws Exception {
        Path hg = repo.resolve(".hg");
        Path bm = "store".equals(name) ? hg.resolve("store/bookmarks") : hg.resolve("bookmarks");
        if (!sameBookmarks(hex(read(bm)), (String) want.get("bookmarks"))) {
            return "bookmarks want " + want.get("bookmarks") + " got " + hex(read(bm));
        }
        if (!java.util.Objects.equals(hex(read(hg.resolve("bookmarks.current"))), want.get("current"))) {
            return "current want " + want.get("current") + " got " + hex(read(hg.resolve("bookmarks.current")));
        }
        if (!java.util.Objects.equals(hex(read(hg.resolve("store/obsstore"))), want.get("obsstore"))) {
            return "obsstore changed";
        }
        String got = hex(read(hg.resolve("store/phaseroots")));
        String w = (String) want.get("phaseroots");
        if (!(got == null ? "" : got).equals(w == null ? "" : w)) {
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            List<Integer> eff = new ArrayList<>();
            for (byte b : st.phases()) {
                eff.add((int) b);
            }
            List<Object> wantPhases = new ArrayList<>();
            for (Object o : (List<?>) want.get("phases")) {
                wantPhases.add(((Number) o).intValue());
            }
            if (!eff.equals(wantPhases)) {
                return "phases want " + wantPhases + " got " + eff;
            }
        }
        for (String junk : new String[] {"store/journal", "journal"}) {
            if (Files.exists(hg.resolve(junk), LinkOption.NOFOLLOW_LINKS)) {
                return "journal left";
            }
        }
        for (String lock : new String[] {"wlock", "store/lock"}) {
            if (Files.exists(hg.resolve(lock), LinkOption.NOFOLLOW_LINKS)) {
                return "lock left: " + lock;
            }
        }
        return null;
    }

    private static byte[] nodeOf(RepoState st, Object rev) {
        return st.revlog().node(((Number) rev).intValue());
    }

    /** 장면 하나를 단계마다 재생한다. 첫 어긋남의 글, 없으면 null. {@code steps} 에 실행한 단계 수를 더한다. */
    static final int[] markSteps = new int[1];

    static String playScene(Map<?, ?> scene, Path repo, int[] steps) throws Exception {
        Path hg = repo.resolve(".hg");
        for (Map.Entry<?, ?> f : ((Map<?, ?>) scene.get("files")).entrySet()) {
            Path t = hg.resolve((String) f.getKey());
            Files.createDirectories(t.getParent());
            Files.write(t, HEX.parseHex((String) f.getValue()));
        }
        int i = 0;
        boolean lastWasMark = false; // 되돌릴 마지막 트랜잭션이 marker 더하기이면 시험 쪽에서 놓은 것이라 rollback 을 재생할 수 없다
        for (Object so : (List<?>) scene.get("steps")) {
            Map<?, ?> s = (Map<?, ?>) so;
            List<?> op = (List<?>) s.get("op");
            String kind = (String) op.get(0);
            if (kind.equals("mark")) {
                // marker 더하기 명령 자체는 이 시험이 다루지 않는다. 재생기는 여기서 장면을 멈추지만(--skip mark) 이 시험은 정답이 보인
                // obsstore 바이트를 시험 쪽에서 놓고 그 뒤의 단계(phase, bookmark, pushkey, rollback)가 hidden 계산에 맞게
                // 이어지는지 재생한다.
                lastWasMark = true;
                String obs = (String) ((Map<?, ?>) s.get("after")).get("obsstore");
                Path obsFile = hg.resolve("store/obsstore");
                if (obs == null) {
                    Files.deleteIfExists(obsFile);
                } else {
                    Files.write(obsFile, HEX.parseHex(obs));
                }
                markSteps[0]++;
                String bad = compareState(repo, (String) scene.get("repo"), (Map<?, ?>) s.get("after"));
                if (bad != null) {
                    return scene.get("id") + "#" + i + " (mark 놓음) " + bad;
                }
                i++;
                continue;
            }
            if (kind.equals("rollback") && lastWasMark) {
                return null;
            }
            if (!kind.equals("rollback")) {
                lastWasMark = "debugobsolete".equals(s.get("txn")); // 정답의 txn 은 되돌릴 마지막 트랜잭션 이름(거절은 새로 만들지 않음)
            }
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            RepoState st = RepoState.of(open);
            List<?> want = (List<?>) s.get("result");
            String got;
            try {
                switch (kind) {
                    case "phase" -> {
                        List<byte[]> targets = new ArrayList<>();
                        for (Object r : (List<?>) op.get(3)) {
                            targets.add(nodeOf(st, r));
                        }
                        PhaseWriter.Result r = PhaseWriter.move(open, null, 0, true, targets, ((Number) op.get(1)).intValue(),
                                (Boolean) op.get(2));
                        got = "ok " + r.changed() + " " + r.notMoved();
                    }
                    case "bmset" -> {
                        BookmarkWriter.place(open, null, 0, true, ((String) op.get(1)).getBytes(StandardCharsets.UTF_8),
                                nodeOf(st, op.get(2)), (Boolean) op.get(3));
                        got = "ok";
                    }
                    case "bmdel" -> {
                        List<byte[]> names = new ArrayList<>();
                        for (Object n : (List<?>) op.get(1)) {
                            names.add(((String) n).getBytes(StandardCharsets.UTF_8));
                        }
                        BookmarkWriter.delete(open, null, 0, names);
                        got = "ok";
                    }
                    case "bmmove" -> {
                        BookmarkWriter.rename(open, null, 0, ((String) op.get(1)).getBytes(StandardCharsets.UTF_8),
                                ((String) op.get(2)).getBytes(StandardCharsets.UTF_8), (Boolean) op.get(3));
                        got = "ok";
                    }
                    case "pushkey" -> {
                        boolean ok;
                        if (op.get(1).equals("bookmarks")) {
                            ok = Pushkey.bookmark(open, null, 0, false, ((String) op.get(2)).getBytes(StandardCharsets.UTF_8),
                                    (String) op.get(3), (String) op.get(4));
                        } else {
                            ok = Pushkey.phase(open, null, 0, false, HEX.parseHex((String) op.get(2)),
                                    Long.parseLong((String) op.get(3)), Long.parseLong((String) op.get(4)));
                        }
                        got = "ok " + (ok ? 1 : 0);
                    }
                    case "rollback" -> {
                        Rollback.rollback(RepoLayout.open(repo), 0, false);
                        got = "ok";
                    }
                    default -> throw new IllegalStateException("op " + kind);
                }
            } catch (UnsupportedOperationException e) {
                throw e;
            } catch (IOException e) {
                got = "refused";
            }
            steps[0]++;
            String label = scene.get("id") + "#" + i + " " + op;
            if (!want.get(0).equals(got.split(" ")[0])) {
                return label + " result want " + want + " got " + got;
            }
            if (want.get(0).equals("ok") && (kind.equals("phase") || kind.equals("pushkey"))
                    && !got.equals("ok " + want.get(1) + (kind.equals("phase") ? " " + want.get(2) : ""))) {
                return label + " result want " + want + " got " + got;
            }
            String bad = compareState(repo, (String) scene.get("repo"), (Map<?, ?>) s.get("after"));
            if (bad != null) {
                return label + " " + bad;
            }
            i++;
        }
        return null;
    }

    // S10 B-86: 모든 쓰기 장면에서 obsstore 가 바이트 그대로임을 본다(rollback, recover 쪽은 RollbackHeapFailureTest)
    @Test
    void writeScenes() throws Exception {
        List<?> scenes = (List<?>) Vectors.json("S10", "write.json.xz");
        assertThat(scenes).hasSize(150);
        RepoBundle bundle = Vectors.bundle("S10", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        int[] steps = new int[1];
        for (Object o : scenes) {
            Map<?, ?> scene = (Map<?, ?>) o;
            Path root = bundle.freshCopy((String) scene.get("repo"));
            try {
                String bad;
                try {
                    bad = playScene(scene, root.resolve((String) scene.get("repo")), steps);
                } catch (UnsupportedOperationException e) {
                    bad = e.toString();
                }
                if (bad != null) {
                    failures.add(bad);
                }
            } finally {
                SafeFiles.deleteTree(root);
            }
        }
        System.out.println("S10 write: " + steps[0] + " steps, " + failures.size() + " failed scenes");
        assertThat(failures).as("failed scenes %d of %d, first: %s", failures.size(), scenes.size(),
                failures.stream().limit(4).toList()).isEmpty();
        assertThat(steps[0]).isGreaterThan(300);
        System.out.println("S10 write: mark steps placed by harness " + markSteps[0]);
    }

    @Test
    void sanityOfHelpers() {
        assertThat(Arrays.equals(new byte[] {1}, new byte[] {1})).isTrue();
    }
}
