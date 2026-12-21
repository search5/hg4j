package check

import io.github.search5.hg4j.HgUser
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.errors.HgErrorKind
import io.github.search5.hg4j.errors.HgLookupException
import io.github.search5.hg4j.errors.HgRejectedException
import io.github.search5.hg4j.model.GraftOutcome
import io.github.search5.hg4j.model.MergeOutcome
import io.github.search5.hg4j.write.BookmarkExpectation
import io.github.search5.hg4j.FileContent
import io.github.search5.hg4j.write.FileChange
import io.github.search5.hg4j.write.FileMode
import io.github.search5.hg4j.write.Landing
import io.github.search5.hg4j.write.ParentSpec
import io.github.search5.hg4j.Phase

/** Flows 5-8: tags, bookmarks, merge dry-run, merge commit, squash, rebase, commit. */
object Flow03Write {
    fun makeTag(hg: Hg, tag: String, node: NodeId, base: NodeId, author: String, msg: String, bm: String) =
        hg.tag().setNames(listOf(tag)).setTarget(node)
            .setParent(ParentSpec.Node(base)).setExpectedParent(base)
            .setUser(HgUser(author)).setMessage(msg)
            .setBookmark(bm, BookmarkExpectation.At(base))
            .call()

    fun removeTag(hg: Hg, tag: String, author: String) =
        hg.tag().setNames(listOf(tag)).setRemove(true).setUser(HgUser(author)).call()

    fun tagErrors(hg: Hg, tag: String, node: NodeId): String = try {
        hg.tag().setNames(listOf(tag)).setTarget(node).call(); "ok"
    } catch (e: HgRejectedException) {
        when (e.kind()) {
            HgErrorKind.TAGNAME -> "이름 형식"
            HgErrorKind.TAGEXISTS -> "이미 있음"
            HgErrorKind.TAGHEAD -> "head 아님"
            HgErrorKind.TAGMISSING -> "없음"
            else -> throw e
        }
    } catch (e: HgLookupException) { "대상 없음" }

    fun secretTags(hg: Hg) = hg.includingSecret().tags().call().map { it.name() to it.visibility() }

    fun deleteSecretTag(hg: Hg, t: String) =
        hg.includingSecret().tag().setNames(listOf(t)).setRemove(true).setPhase(Phase.SECRET).call()

    fun bookmarkMove(hg: Hg, n: String, node: NodeId) {
        hg.includingSecret().bookmark().setName(n).setTarget(node).setForce(true).call()
        hg.includingSecret().bookmark().setName(n).setDelete(true).call()
    }

    fun canMerge(hg: Hg, left: NodeId, right: NodeId): Boolean =
        hg.includingSecret().treeMerge().setOurs(left).setTheirs(right).call().conflicts().isEmpty()

    fun mergeDryRun(hg: Hg, left: NodeId, right: NodeId): Boolean =
        when (val o = hg.includingSecret().merge().setP1(left).setP2(right).setDryRun(true).call()) {
            is MergeOutcome.Created -> true
            is MergeOutcome.Conflicted -> { println(o.files().map { it.path() }); false }
            is MergeOutcome.NoChange -> true
        }

    fun merge(hg: Hg, left: NodeId, right: NodeId, u: String, m: String, branch: String): NodeId? {
        val landing = Landing(branch, BookmarkExpectation.At(left), true, null)
        val out = hg.includingSecret().merge().setP1(left).setP2(right).setUser(HgUser(u)).setMessage(m)
            .setAllowAncestorMerge(true).setLanding(landing).call()
        return when (out) {
            is MergeOutcome.Created -> out.node()
            is MergeOutcome.Conflicted, is MergeOutcome.NoChange -> null
        }
    }

    fun squash(hg: Hg, l: NodeId, r: NodeId) =
        hg.includingSecret().squash().setP1(l).setP2(r).setUser(HgUser("a")).setMessage("m").call()

    fun rebase(hg: Hg, left: NodeId, ids: List<NodeId>, dry: Boolean): NodeId? =
        when (val o = hg.includingSecret().graft().setDestination(left).setSources(ids.reversed()).setDryRun(dry).call()) {
            is GraftOutcome.Applied -> o.steps().last().result()
            is GraftOutcome.Conflicted -> null
            is GraftOutcome.NoChange -> null
        }

    fun commit(hg: Hg, parent: NodeId) =
        hg.commit().setParent(ParentSpec.Node(parent)).setUser(HgUser("a")).setMessage("m")
            .setBookmark("main", BookmarkExpectation.Absent())
            .addChange(FileChange.Put("a.txt", FileContent.of("x".toByteArray()), FileMode.REGULAR))
            .addChange(FileChange.Put("b.txt", FileContent { java.io.ByteArrayInputStream(ByteArray(1)) }, FileMode.EXECUTABLE))
            .addChange(FileChange.Delete("c.txt"))
            .call()
}
