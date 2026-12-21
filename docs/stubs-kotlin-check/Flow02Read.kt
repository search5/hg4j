package check

import io.github.search5.hg4j.BranchName
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.RevisionSelector
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.errors.HgErrorKind
import io.github.search5.hg4j.errors.HgLimitException
import io.github.search5.hg4j.errors.HgLookupException
import io.github.search5.hg4j.model.PathEntry
import io.github.search5.hg4j.model.TreeEntry

/** Flows 2-4: name resolution, tags, bookmarks, branches, lookups, commit lists, folders, file reads. */
object Flow02Read {
    /** Resolves a name: null when nothing matches, an exception when the name is ambiguous. */
    fun resolve(hg: Hg, spec: String): NodeId? = when {
        spec.startsWith("refs/heads/") -> {
            val n = spec.removePrefix("refs/heads/")
            hg.bookmarks().call().firstOrNull { it.name() == n }?.node()
        }
        spec.startsWith("refs/tags/") ->
            hg.tags().setName(spec.removePrefix("refs/tags/")).call().singleOrNull()?.node()
        else -> try {
            hg.resolve().setName(spec).call()
        } catch (e: HgLookupException) {
            if (e.kind() == HgErrorKind.UNKNOWN) null else throw e
        }
    }

    fun byHexPrefix(hg: Hg, sha: String): NodeId? =
        try { hg.resolve().setHexPrefixOnly(sha).call() } catch (e: HgLookupException) {
            when (e.kind()) { HgErrorKind.UNKNOWN, HgErrorKind.AMBIGUOUS -> null; else -> throw e }
        }

    fun tags(hg: Hg): Map<String, String> =
        hg.tags().call().filter { it.name() != "tip" }.associate { it.name() to it.node().toHex() }

    fun bookmarks(hg: Hg) = hg.includingSecret().use { it.bookmarks().call() }.map { it.name() to it.node() }

    fun defaultTip(hg: Hg): NodeId? =
        hg.branches().setBranch(BranchName("default")).call().firstOrNull()?.node()

    fun changeset(hg: Hg, n: NodeId) {
        val c = hg.changesets().addNode(n).call()[n] ?: return
        println("${c.user().text()} ${c.date().toEpochSecond()} ${c.files()} ${c.description()} " +
            "${c.branch().value()} ${c.extra()} ${c.parent1()} ${c.parent2().isZero} ${c.tzSeconds()}")
    }

    fun many(hg: Hg, ids: List<NodeId>): Map<NodeId, io.github.search5.hg4j.model.Changeset> =
        hg.changesets().setNodes(ids).call()

    fun parentOf(hg: Hg, n: NodeId) = hg.changesets().addNode(n).call()[n]!!.parent1()
        .takeUnless { it.isZero }

    fun page(hg: Hg, start: NodeId, path: String, page: Int, size: Int) =
        hg.log().setStart(start).setPath(path).setSkip((page * size).toLong()).setMaxCount(size).call()
            .use { it.toBoundedList(size) }

    fun lastChange(hg: Hg, node: NodeId, file: String) =
        hg.log().setStart(node).setPath(file).setMaxCount(1).call().use { it.firstOrNull() }

    fun range(hg: Hg, new: NodeId, old: List<NodeId>, max: Int) =
        hg.range().setInclude(new).setExclude(old).call().use { it.toBoundedList(max) }

    fun ancestor(hg: Hg, a: NodeId, d: NodeId): Boolean = hg.ancestry().setAncestor(a).setDescendant(d).call()

    fun folder(hg: Hg, node: NodeId, dir: String) {
        hg.tree().setRevision(node).setFolder(dir).setDepth(1).setIncludeLastChange(true).call().use { cur ->
            for (e in cur) {
                val kind = when (e) {
                    is TreeEntry.File -> "file ${e.size()} ${e.kind()}"
                    is TreeEntry.Folder -> "dir"
                }
                println("${e.name()} ${e.lastChange()} $kind")
            }
        }
    }

    fun pathKind(hg: Hg, node: NodeId, p: String): String = when (val e = hg.manifest().setRevision(node).setPath(p).findOne()) {
        is PathEntry.File -> "file ${e.entry().kind()}"
        is PathEntry.Folder -> "folder ${e.path()}"
        null -> "none"
    }

    fun readme(hg: Hg, head: NodeId, candidates: Set<String>): ByteArray? {
        val f = hg.tree().setRevision(head).setDepth(1).call().use { cur ->
            cur.asSequence().filterIsInstance<TreeEntry.File>().firstOrNull { it.name() in candidates }
        } ?: return null
        return hg.cat().setRevision(head).setPath(f.path()).call()
    }

    fun file(hg: Hg, node: NodeId, p: String) {
        val size = hg.cat().setRevision(node).setPath(p).size()
        val head = hg.cat().setRevision(node).setPath(p).readHead(65536)
        val binary = head.any { it == 0.toByte() }
        if (!binary && size < 1_000_000) println(String(hg.cat().setRevision(node).setPath(p).call()))
        hg.cat().setRevision(RevisionSelector.Node(node)).setPath(p).openStream().use { it.read() }
    }

    fun lfsMissing(hg: Hg, node: NodeId, p: String) {
        try { hg.cat().setRevision(node).setPath(p).call() } catch (e: HgLookupException) {
            if (e.kind() == HgErrorKind.LFS_MISSING) println(e.missingObjects().map { it.oid() })
        }
    }

    /** annotate (blame): collects the authors of the given lines of a file, to be used as an author set by the caller. Binary files, missing files and limit overruns yield an empty set. */
    fun authorsOfLines(hg: Hg, node: NodeId, p: String, lines: Set<Int>): Set<String> = try {
        val r = hg.annotate().setRevision(node).setPath(p).setFollowCopies(true).setIgnoreSpaceAtEol(true).call()
        if (r.isBinary) emptySet()
        else lines.filter { it in 0 until r.lineCount() }.map { r.origin(it).author() }.toSet()
    } catch (e: HgLookupException) {
        emptySet()
    } catch (e: HgLimitException) {
        emptySet()
    }
}
