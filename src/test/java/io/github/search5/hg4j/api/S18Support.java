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

import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import java.nio.file.Path;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S18 시험 공용: 정답 저장소 묶음(vectors/S18/repos.tar.xz)에서 복사본을 열고 개정 번호의 node 를 찾는다. */
final class S18Support {
    static final HgScope V = HgScope.VISIBLE;
    static final HgScope S = HgScope.INCLUDING_SECRET;
    static final HgScope B = HgScope.INCLUDING_SECRET_AND_HIDDEN;
    static final HgScope[] ALL = {V, S, B};

    private S18Support() {}

    static Path copy(String... names) throws Exception {
        RepoBundle b = Vectors.bundle("S18", "repos.tar.xz");
        return b.freshCopy(names);
    }

    static Hg open(Path root, String name, HgScope scope) throws Exception {
        return Hg.open(root.resolve(name), OpenOptions.defaults().scope(scope));
    }

    /** 가려진 것까지 모두 보이는 핸들로 개정 번호의 node 를 얻는다. */
    static NodeId node(Hg hg, long rev) throws Exception {
        return hg.includingSecretAndHidden().resolve().setSelector(new RevisionSelector.Rev(rev)).call();
    }

    /** 풀이 결과의 오류 종류(풀리면 "OK"). */
    static String kind(Hg hg, RevisionSelector sel) throws Exception {
        try {
            hg.resolve().setSelector(sel).call();
            return "OK";
        } catch (HgLookupException e) {
            return e.kind().name();
        }
    }

    static String message(Hg hg, RevisionSelector sel) throws Exception {
        try {
            hg.resolve().setSelector(sel).call();
            return null;
        } catch (HgLookupException e) {
            return e.getMessage();
        }
    }

    static void delete(Path root) throws Exception {
        SafeFiles.deleteTree(root);
    }
}
