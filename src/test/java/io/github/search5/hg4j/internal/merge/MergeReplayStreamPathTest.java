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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;

/**
 * M-6, M-3 의 두 길이 같은 결과를 내는지 본다: {@link MergeReplayVectorTest} 를 그대로 돌리되 모든 파일을 흘려 읽는 길(내용을 배열로 올리지
 * 않고 지문으로 같은 내용과 NUL 을 판정)로 보내고, 새 파일 개정의 내용 기억을 끄고 매번 다시 계산하게 하며, 새 파일 개정은 모두 흘려 해시하고 흘려 쓰는 길로 보낸다. 전역 값을 바꾸므로 다른 시험과 겹치지 않게 serial 이다.
 */
@Tag("serial")
class MergeReplayStreamPathTest extends MergeReplayVectorTest {
    private static long savedMin;
    private static long savedBudget;
    private static long savedNew;

    @BeforeAll
    static void streamEverything() {
        savedMin = Files.streamMin;
        savedBudget = Files.cacheBudget;
        Files.streamMin = 0;
        Files.cacheBudget = 0;
        // 새 파일 개정도 모두(빈 글 포함) 힙에 올리지 않고 흘려 해시하고 흘려 쓴다(M-6): 정답 node 와 같아야 한다
        savedNew = Files.streamNewMin;
        Files.streamNewMin = -1;
    }

    @AfterAll
    static void restore() {
        Files.streamMin = savedMin;
        Files.cacheBudget = savedBudget;
        Files.streamNewMin = savedNew;
    }
}
