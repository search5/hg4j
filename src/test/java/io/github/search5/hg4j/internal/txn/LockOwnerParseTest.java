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
 * S02 A-8, A-10 / R3-08: rules for reading the pid column of a lock owner string. Observed with real hg 7.2 (whether a dead pid with the same host and ns is broken as a stale lock):
 * the pid column is read as a Python integer, so surrounding whitespace, a line feed, a leading {@code +}, leading zeros and underscores between digits ({@code 1_747_000}) are accepted and the lock is broken. 0, a negative value, an empty value, a non-number
 * ({@code abc}, {@code 1e3}, {@code 0x10}) and a trailing underscore mean the lock is held, and a value beyond a 32-bit integer makes hg die with an exception (this library
 * does not break the lock and treats it as held). A different host or ns, or a missing ns, also means held. hg treats a negative pid as a process group and breaks the lock if the group does not exist,
 * but this library does not break it (a known difference, on the safe side).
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
        String digits = "1" + "0".repeat(0) + "_000_000_0"; // Python accepts underscores between digits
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
