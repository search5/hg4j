package check

import io.github.search5.hg4j.HgEnvironment
import io.github.search5.hg4j.HgUser
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.OpenOptions
import io.github.search5.hg4j.api.Hg
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Flow 7: the Kotlin examples from the migration guide plus calls to the newer API. Compile-only; nothing is executed.
 * The guide's examples are copied from the compiled form in this file.
 */
object Flow07Guide {
    /** Pull request merge: base is the default handle; only commands that need secret changesets are built from includingSecret(). */
    fun pullRequestMerge(dir: Path, env: HgEnvironment, owner: String, name: String, targetHex: String, prHeadHex: String,
                         loginId: String, email: String, message: String) {
        Hg.open(dir, OpenOptions.defaults().environment(env).displayName("$owner/$name")).use { hg ->
            val outcome = hg.includingSecret().merge()
                .setP1(NodeId.fromHex(targetHex))
                .setP2(NodeId.fromHex(prHeadHex))
                .setUser(HgUser("$loginId <$email>"))
                .setMessage(message)
                .setDate(OffsetDateTime.now())
                .call()
            check(outcome.toString().isNotEmpty())

            // mergeability check (nothing is written to the repository)
            val tr = hg.includingSecret().treeMerge()
                .setOurs(NodeId.fromHex(targetHex)).setTheirs(NodeId.fromHex(prHeadHex)).call()
            check(tr.toString().isNotEmpty())

            // merge preview
            val a = NodeId.fromHex(targetHex)
            val b = NodeId.fromHex(prHeadHex)
            val preview = hg.includingSecret().merge().setP1(a).setP2(b)
                .setAllowAncestorMerge(true).setDryRun(true).call()
            check(preview.toString().isNotEmpty())

            // preview of whether a rebase is possible
            val g = hg.includingSecret().graft()
                .setDestination(NodeId.fromHex(targetHex)).setSources(listOf(NodeId.fromHex(prHeadHex)))
                .setUser(HgUser("$loginId <$email>")).setDate(OffsetDateTime.now())
                .setDryRun(true).call()
            check(g.toString().isNotEmpty())
        }
    }

    /** Section 3.1b: warming the branch cache and bounding query time. */
    fun warmAndDeadline(hg: Hg) {
        val warmed = hg.warmBranchCache().call()
        check(warmed.toString().isNotEmpty())
        hg.log().setTimeout(Duration.ofSeconds(30)).call()
        hg.branches().setTimeout(Duration.ofSeconds(30)).call()
        hg.status().setTimeout(Duration.ofSeconds(30)).call()
    }
}
