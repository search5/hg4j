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
package apiusage;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.TagResult;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Flows 5-8: tags, bookmarks, merge dry run, merge commit, squash, graft, and commit. */
public final class JFlow03Write {
    private JFlow03Write() {}

    static TagResult makeTag(Hg hg, String tag, NodeId node, NodeId base, String author, String msg, String bm)
            throws HgException {
        return hg.tag().setNames(List.of(tag)).setTarget(node)
                .setParent(new ParentSpec.Node(base)).setExpectedParent(base)
                .setUser(new HgUser(author)).setMessage(msg)
                .setBookmark(bm, new BookmarkExpectation.At(base))
                .call();
    }

    static TagResult removeTag(Hg hg, String tag, String author) throws HgException {
        return hg.tag().setNames(List.of(tag)).setRemove(true).setUser(new HgUser(author)).call();
    }

    /** Error branching: the exception class is the unit of different handling; {@code kind()} is a plain discriminator. */
    static String tagErrors(Hg hg, String tag, NodeId node) throws HgException {
        try {
            hg.tag().setNames(List.of(tag)).setTarget(node).call();
            return "ok";
        } catch (HgRejectedException e) {
            return switch (e.kind()) {
                case TAGNAME -> "이름 형식";
                case TAGEXISTS -> "이미 있음";
                case TAGHEAD -> "head 아님";
                case TAGMISSING -> "없음";
                default -> throw e;
            };
        } catch (HgLookupException e) {
            return "대상 없음";
        }
    }

    static List<String> secretTags(Hg hg) throws HgException {
        try (Hg s = hg.includingSecret()) {
            return s.tags().call().stream().map(t -> t.name() + ":" + t.visibility()).toList();
        }
    }

    static void deleteSecretTag(Hg hg, String t) throws HgException {
        try (Hg s = hg.includingSecret()) {
            s.tag().setNames(List.of(t)).setRemove(true).setPhase(Phase.SECRET).call();
        }
    }

    static void bookmarkMove(Hg hg, String n, NodeId node) throws HgException {
        try (Hg s = hg.includingSecret()) {
            s.bookmark().setName(n).setTarget(node).setForce(true).call();
            s.bookmark().setName(n).setDelete(true).call();
        }
    }

    static boolean canMerge(Hg hg, NodeId left, NodeId right) throws HgException {
        try (Hg s = hg.includingSecret()) {
            return s.treeMerge().setOurs(left).setTheirs(right).call().conflicts().isEmpty();
        } catch (HgLimitException tooLarge) {
            return false;
        }
    }

    static boolean mergeDryRun(Hg hg, NodeId left, NodeId right) throws HgException {
        try (Hg s = hg.includingSecret()) {
            MergeOutcome o = s.merge().setP1(left).setP2(right).setDryRun(true).call();
            return switch (o) {
                case MergeOutcome.Created c -> true;
                case MergeOutcome.Conflicted c -> {
                    c.files().forEach(f -> System.out.println(f.path()));
                    yield false;
                }
                case MergeOutcome.NoChange n -> true;
            };
        }
    }

    static @Nullable NodeId merge(Hg hg, NodeId left, NodeId right, String u, String m, String branch)
            throws HgException {
        Landing landing = new Landing(branch, new BookmarkExpectation.At(left), true, null);
        try (Hg s = hg.includingSecret()) {
            MergeOutcome out = s.merge().setP1(left).setP2(right).setUser(new HgUser(u)).setMessage(m)
                    .setAllowAncestorMerge(true).setLanding(landing).call();
            if (out instanceof MergeOutcome.Created c) return c.node();
            return null;
        }
    }

    static void squash(Hg hg, NodeId l, NodeId r) throws HgException {
        try (Hg s = hg.includingSecret()) {
            s.squash().setP1(l).setP2(r).setUser(new HgUser("a")).setMessage("m").call();
        }
    }

    static @Nullable NodeId graft(Hg hg, NodeId left, List<NodeId> ids, boolean dry) throws HgException {
        try (Hg s = hg.includingSecret()) {
            GraftOutcome o = s.graft().setDestination(left).setSources(ids.reversed()).setDryRun(dry).call();
            if (o instanceof GraftOutcome.Applied a) {
                return a.steps().getLast().result();
            }
            return null;
        }
    }

    static CommitResult commit(Hg hg, NodeId parent) throws HgException {
        return hg.commit().setParent(new ParentSpec.Node(parent)).setUser(new HgUser("a")).setMessage("m")
                .setBookmark("main", new BookmarkExpectation.Absent())
                .addChange(new FileChange.Put("a.txt", FileContent.of("x".getBytes(StandardCharsets.UTF_8)),
                        FileMode.REGULAR))
                .addChange(new FileChange.Put("b.txt", () -> new ByteArrayInputStream(new byte[1]),
                        FileMode.EXECUTABLE))
                .addChange(new FileChange.Delete("c.txt"))
                .call();
    }
}
