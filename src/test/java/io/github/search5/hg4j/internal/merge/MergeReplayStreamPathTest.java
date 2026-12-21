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
 * Checks that the two paths of M-6 and M-3 give the same result: runs {@link MergeReplayVectorTest} unchanged but routes every file through the streaming read path (equality and NUL are decided by
 * fingerprint without loading content into an array), turns off the cache of new file-revision content so it is recomputed every time, and sends every new file revision through streaming hash and streaming write. It changes global values, so it runs serially to avoid overlapping other tests.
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
        // every new file revision, including empty content, is hashed and written as a stream without loading it onto the heap (M-6): the node must equal the golden node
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
