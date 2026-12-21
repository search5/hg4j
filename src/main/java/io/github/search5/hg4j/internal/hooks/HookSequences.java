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
package io.github.search5.hg4j.internal.hooks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reference lists of the hook order of each operation.
 *
 * <p>The code that calls hooks (transactions, push reception, commit) follows these lists. Count arguments are the number of
 * repetitions of an entry that runs "once per item" ({@code *}). If {@code locks} is true, {@code prewlock} and
 * {@code prelock} precede {@code pretxnopen} of a write transaction (every write takes the working-copy lock as well).
 *
 * @implNote The additional {@code prewlock} that Mercurial runs inside and after a transaction is not reproduced.
 */
public final class HookSequences {
    private HookSequences() {}

    /** Returns the lock hooks that precede a transaction, or none. */
    private static List<String> locks(boolean locks) {
        return locks ? List.of("prewlock", "prelock") : List.of();
    }

    /** Appends {@code hook} {@code times} times. */
    private static void add(List<String> out, String hook, int times) {
        out.addAll(Collections.nCopies(times, hook));
    }

    /**
     * Order for a wire bundle2 push (changegroup and bookmark parts). Without new changesets there are no changegroup hooks, and
     * without bookmarks or phases there are no hooks of that family (this includes pushes that change only bookmarks or only
     * phases).
     *
     * @param newChangesets number of new changesets received
     * @param bookmarks number of bookmarks changed
     * @param phases number of phase changes
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> wirePush(int newChangesets, int bookmarks, int phases, boolean locks) {
        List<String> s = new ArrayList<>(locks(locks));
        s.add("pretxnopen");
        if (newChangesets > 0) {
            s.addAll(List.of("prechangegroup", "pretxnchangegroup"));
        }
        add(s, "prepushkey", bookmarks);
        add(s, "pretxnclose-bookmark", bookmarks);
        add(s, "pretxnclose-phase", phases);
        s.add("pretxnclose");
        add(s, "pushkey", bookmarks);
        add(s, "txnclose-bookmark", bookmarks);
        add(s, "txnclose-phase", phases);
        s.add("txnclose");
        if (newChangesets > 0) {
            s.add("changegroup");
            add(s, "incoming", newChangesets);
        }
        return s;
    }

    /**
     * Order for a bundle1 push: after the changegroup transaction, one separate {@code pushkey} command per bookmark.
     *
     * @param newChangesets number of new changesets received
     * @param phases number of phase changes
     * @param bookmarks number of bookmarks changed
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> bundle1Push(int newChangesets, int phases, int bookmarks, boolean locks) {
        List<String> s = new ArrayList<>(libraryUnbundle(newChangesets, phases, locks));
        for (int i = 0; i < bookmarks; i++) {
            s.addAll(pushkeyBookmark(locks));
        }
        return s;
    }

    /**
     * Order for one bookmark through the {@code pushkey} command: {@code prepushkey} runs outside the transaction and before the lock hooks.
     *
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> pushkeyBookmark(boolean locks) {
        List<String> s = new ArrayList<>(List.of("prepushkey"));
        s.addAll(locks(locks));
        s.addAll(List.of("pretxnopen", "pretxnclose-bookmark", "pretxnclose", "txnclose-bookmark", "txnclose", "pushkey"));
        return s;
    }

    /**
     * Order for phases through the {@code pushkey} command.
     *
     * @param phases number of phase changes
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> pushkeyPhase(int phases, boolean locks) {
        List<String> s = new ArrayList<>(List.of("prepushkey"));
        s.addAll(locks(locks));
        s.add("pretxnopen");
        add(s, "pretxnclose-phase", phases);
        s.add("pretxnclose");
        add(s, "txnclose-phase", phases);
        s.addAll(List.of("txnclose", "pushkey"));
        return s;
    }

    /**
     * Order for a {@code pushkey} command that changes nothing because the old value differs (the answer is a failure).
     *
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> pushkeyNoChange(boolean locks) {
        List<String> s = new ArrayList<>(List.of("prepushkey"));
        s.addAll(locks(locks));
        s.addAll(List.of("pretxnopen", "pretxnclose", "txnclose", "pushkey"));
        return s;
    }

    /**
     * Order for a pull on the server side (the usual request sequence of a client); if there is nothing to send, only {@code prelistkeys} and {@code listkeys}.
     *
     * @param anythingToSend true if the request has changesets to send
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> wirePull(boolean anythingToSend) {
        return anythingToSend ? List.of("preoutgoing", "prelistkeys", "listkeys", "outgoing") : List.of("prelistkeys", "listkeys");
    }

    /**
     * Order for a stream clone: it takes the store lock, so {@code prelock} comes first, and there are no {@code preoutgoing} and {@code outgoing}.
     *
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> streamClone() {
        return List.of("prelock", "prelistkeys", "listkeys");
    }

    /**
     * Order for a library unbundle.
     *
     * @param newChangesets number of new changesets received
     * @param phases number of phase changes
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> libraryUnbundle(int newChangesets, int phases, boolean locks) {
        return libraryPull(newChangesets, 0, phases, locks);
    }

    /**
     * Order for a library pull: bookmark hooks stand where they do for a wire push, and there is no {@code pushkey} hook.
     *
     * @param newChangesets number of new changesets received
     * @param bookmarks number of bookmarks changed
     * @param phases number of phase changes
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> libraryPull(int newChangesets, int bookmarks, int phases, boolean locks) {
        List<String> s = new ArrayList<>(locks(locks));
        s.addAll(List.of("pretxnopen", "prechangegroup", "pretxnchangegroup"));
        add(s, "pretxnclose-bookmark", bookmarks);
        add(s, "pretxnclose-phase", phases);
        s.add("pretxnclose");
        add(s, "txnclose-bookmark", bookmarks);
        add(s, "txnclose-phase", phases);
        s.add("txnclose");
        s.add("changegroup");
        add(s, "incoming", newChangesets);
        return s;
    }

    /**
     * Order for the bookmark command.
     *
     * @param locks true to include the lock hooks {@code prewlock} and {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> bookmarkCommand(boolean locks) {
        List<String> s = new ArrayList<>(locks(locks));
        s.addAll(List.of("pretxnopen", "pretxnclose-bookmark", "pretxnclose", "txnclose-bookmark", "txnclose"));
        return s;
    }

    /**
     * Order for the phase command.
     *
     * @param phases number of phase changes
     * @param locks true to include the lock hook {@code prelock} before {@code pretxnopen}
     * @return the hook types in the order they run, one entry per call
     * @apiNote Unlike the other writes, a local phase move takes only the store lock, so {@code prewlock} never runs (as with
     *     {@code hg phase} in Mercurial 7.2).
     */
    public static List<String> phaseCommand(int phases, boolean locks) {
        List<String> s = new ArrayList<>();
        if (locks) {
            s.add("prelock");
        }
        s.add("pretxnopen");
        add(s, "pretxnclose-phase", phases);
        s.add("pretxnclose");
        add(s, "txnclose-phase", phases);
        s.add("txnclose");
        return s;
    }

    /**
     * Order for a commit: the lock hooks come before {@code precommit} (they have already run even if {@code precommit} rejects). If the new commit is public there are no phase hooks.
     *
     * @param bookmarks number of bookmarks changed
     * @param phases number of phase changes
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> commit(int bookmarks, int phases) {
        List<String> s = new ArrayList<>(List.of("prewlock", "prelock", "precommit"));
        closeAndCommit(s, bookmarks, phases, "commit");
        return s;
    }

    /**
     * Order for a tag: after {@code pretag} the commit order follows, and {@code tag} comes after {@code pretxnclose} and before {@code txnclose*}.
     *
     * @param bookmarks number of bookmarks changed
     * @param phases number of phase changes
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> tag(int bookmarks, int phases) {
        List<String> s = new ArrayList<>(List.of("prewlock", "prelock", "pretag", "precommit"));
        s.addAll(List.of("pretxnopen", "pretxncommit"));
        add(s, "pretxnclose-bookmark", bookmarks);
        add(s, "pretxnclose-phase", phases);
        s.addAll(List.of("pretxnclose", "tag"));
        add(s, "txnclose-bookmark", bookmarks);
        add(s, "txnclose-phase", phases);
        s.addAll(List.of("txnclose", "commit"));
        return s;
    }

    /**
     * Order for an in-memory merge, graft, or squash without a working copy: there are no {@code precommit} and {@code commit}.
     *
     * @param bookmarks number of bookmarks changed
     * @param phases number of phase changes
     * @return the hook types in the order they run, one entry per call
     */
    public static List<String> memoryMerge(int bookmarks, int phases) {
        List<String> s = new ArrayList<>(List.of("prewlock", "prelock"));
        closeAndCommit(s, bookmarks, phases, null);
        return s;
    }

    private static void closeAndCommit(List<String> s, int bookmarks, int phases, String after) {
        s.addAll(List.of("pretxnopen", "pretxncommit"));
        add(s, "pretxnclose-bookmark", bookmarks);
        add(s, "pretxnclose-phase", phases);
        s.add("pretxnclose");
        add(s, "txnclose-bookmark", bookmarks);
        add(s, "txnclose-phase", phases);
        s.add("txnclose");
        if (after != null) {
            s.add(after);
        }
    }
}
