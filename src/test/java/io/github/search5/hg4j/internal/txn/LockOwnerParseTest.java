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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * S02 A-8, A-10 / R3-08: 잠금 소유자 문자열의 pid 칸을 읽는 규칙. 실제 hg 7.2 관찰(같은 host 와 ns 의 죽은 pid 에 대해 낡은 잠금으로 깨는가):
 * pid 칸은 파이썬 정수 읽기라 앞뒤 공백, 줄바꿈, 앞 {@code +}, 앞 0, 숫자 사이 밑줄({@code 1_747_000})을 받아 깬다. 0, 음수, 빈 값, 숫자
 * 아님({@code abc}, {@code 1e3}, {@code 0x10}), 끝 밑줄은 잡혀 있는 것이고, 32비트 정수를 넘는 값은 hg 가 예외로 죽는다(이 라이브러리는
 * 깨지 않고 잡혀 있는 것으로 본다). host/ns 가 다르거나 ns 가 빠져도 잡혀 있다. 음수 pid 는 hg 가 프로세스 그룹으로 보아 그룹이 없으면
 * 깨지만 이 라이브러리는 깨지 않는다(알려진 다름, 안전한 쪽).
 */
class LockOwnerParseTest {
    private static String prefix() {
        String s = RepoLock.selfOwner();
        return s.substring(0, s.lastIndexOf(':') + 1);
    }

    private static String dead() throws Exception {
        return Long.toString(StateRepos.deadPid());
    }

    @Test
    void aPlainDeadPidIsStale() throws Exception {
        assertThat(RepoLock.isStale(prefix() + dead())).isTrue();
    }

    @Test
    void pythonStyleIntegerSpellingsOfADeadPidAreStaleToo() throws Exception {
        String d = dead();
        for (String spelled : List.of(" " + d, d + " ", d + "\n", "+" + d, "00" + d, " \t" + d + "\r\n")) {
            assertThat(RepoLock.isStale(prefix() + spelled)).as("[%s]".formatted(spelled)).isTrue();
        }
        String digits = "1" + "0".repeat(0) + "_000_000_0"; // 파이썬은 숫자 사이 밑줄을 받는다
        assertThat(RepoLock.isStale(prefix() + digits)).as("밑줄 낀 큰 pid(살아 있는 프로세스 없음)").isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0", "-1", "", " ", "abc", "1e3", "0x10", "12:34", "5_", "_5", "1__0", "+", "-", "٣٤٥٦٧٨٩٠١٢"})
    void unreadableOrNeverStalePidsAreHeld(String pid) {
        assertThat(RepoLock.isStale(prefix() + pid)).as("[%s]".formatted(pid)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2147483648", "4294967297", "99999999999", "99999999999999999999999"})
    void pidsBeyondTheThirtyTwoBitRangeAreHeldWhereHgCrashes(String pid) {
        assertThat(RepoLock.isStale(prefix() + pid)).as(pid).isFalse();
    }

    @Test
    void theLargestPidTheKernelCouldNameIsJudgedByWhetherItRuns() {
        assertThat(RepoLock.isStale(prefix() + "2147483647")).isTrue();
    }

    @Test
    void anOtherHostNamespaceOrMissingNamespaceIsHeld() throws Exception {
        String d = dead();
        assertThat(RepoLock.isStale("otherhost/effffffc:" + d)).isFalse();
        String host = prefix().substring(0, prefix().indexOf('/'));
        assertThat(RepoLock.isStale(host + ":" + d)).isFalse();
        assertThat(RepoLock.isStale(host + "/:" + d)).isFalse();
        assertThat(RepoLock.isStale(":" + d)).isFalse();
        assertThat(RepoLock.isStale(host + "/0:" + d)).isFalse();
    }
}
