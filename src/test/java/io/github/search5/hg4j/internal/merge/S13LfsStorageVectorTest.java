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

import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * S13 L-3(병합, squash, graft 가 새로 만드는 파일 개정의 저장): 정답 {@code lfs} 계열의 새 changeset 이 만든 파일 개정의 저장 글이 정답과
 * 같아야 한다(LFS 개정은 포인터를 {@code 0x2000} 표시의 전체 글로, 아니면 머리를 뗀 내용). 포인터가 가리키는 객체는 저장소에 있고
 * 요구 {@code lfs} 가 있어야 한다. node 는 저장 형태와 무관하게 실제 내용의 해시라서 node 비교(MergeReplayVectorTest)로는 보이지 않는다.
 */
class S13LfsStorageVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void lfs_계열의_새_파일_개정은_정답과_같은_저장_글이다() throws Exception {
        List<String> bad = new ArrayList<>();
        int checked = 0;
        int lfsRevisions = 0;
        for (S13Golden.Scene s : S13Golden.scenes()) {
            if (!s.family().equals("lfs")) {
                continue;
            }
            OpenRepo repo = S13Golden.open(s);
            Map<Object, Object> server = null;
            for (Map<?, ?> op : s.ops()) {
                Map<?, ?> args = (Map<?, ?>) op.get("args");
                if ("tree".equals(args.get("op"))) {
                    continue;
                }
                Map<?, ?> exp = (Map<?, ?>) op.get("expected");
                String err = MergeReplayVectorTest.apply(repo, op, server);
                if (err != null) {
                    bad.add(s.id() + ": 적용 " + err);
                    continue;
                }
                if (!"OK".equals(exp.get("status")) || exp.get("new") == null) {
                    continue;
                }
                RepoState st = RepoState.of(repo);
                for (Object o : (List<?>) exp.get("new")) {
                    Map<?, ?> n = (Map<?, ?>) o;
                    int rev = st.revlog().find(HEX.parseHex((String) n.get("node")));
                    if (rev < 0) {
                        continue; // 미리 보기
                    }
                    var man = new Files(st, LfsObjectAccess.local(repo.lfsObjectsDir())).manifest(rev);
                    for (Map.Entry<?, ?> fe : ((Map<?, ?>) n.get("files")).entrySet()) {
                        String path = S13Golden.lat(S13Golden.b64(fe.getKey()));
                        var ent = man.get(path);
                        if (ent == null) {
                            continue;
                        }
                        Filelog fl = st.filelog(io.github.search5.hg4j.internal.merge.Files.bytes(path));
                        int frev = fl.revlog().find(HEX.parseHex(ent.node()));
                        byte[] want = S13Golden.b64(((Map<?, ?>) fe.getValue()).get("text"));
                        boolean ext = (fl.revlog().flags(frev) & Revlog.FLAG_EXTSTORED) != 0;
                        byte[] got = fl.content(frev);
                        checked++;
                        String pointerWanted = new String(want, java.nio.charset.StandardCharsets.ISO_8859_1);
                        boolean wantLfs = pointerWanted.startsWith("version https://git-lfs.github.com/spec/v1\n");
                        if (wantLfs) {
                            lfsRevisions++;
                        }
                        if (ext != wantLfs) {
                            bad.add(s.id() + ": " + path + " LFS 표시 " + ext + " 기대 " + wantLfs);
                        } else if (!Arrays.equals(got, want)) {
                            bad.add(s.id() + ": " + path + " 저장 글이 다름");
                        } else if (ext) {
                            LfsPointer p = LfsPointer.parse(got);
                            if (!java.nio.file.Files.isRegularFile(LfsObjectDir.of(repo.layout()).path(p.oid()))) {
                                bad.add(s.id() + ": " + path + " 객체 없음 " + p.oid());
                            }
                        }
                    }
                }
            }
            if (lfsRevisions > 0 && !repo.requirements().contains("lfs")) {
                bad.add(s.id() + ": 요구 lfs 없음");
            }
        }
        assertThat(checked).isGreaterThan(0);
        assertThat(lfsRevisions).as("정답에 LFS 새 개정이 있다").isGreaterThan(0);
        assertThat(bad).as("검사한 새 파일 개정 %d, 그중 LFS %d", checked, lfsRevisions).isEmpty();
    }
}
