package check

import io.github.search5.hg4j.HgEnvironment
import io.github.search5.hg4j.HgLimits
import io.github.search5.hg4j.HgScope
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.OpenOptions
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.model.RepositoryInfo
import io.github.search5.hg4j.repo.ServerFeatures
import java.nio.file.Path
import java.time.Duration

/** Flow 1: build an environment, open and close a repository (use), init, configure. */
object Flow01Open {
    val env: HgEnvironment = HgEnvironment.builder()
        .bookmarkExclusion { it.startsWith("yona/") }
        .limits(HgLimits.builder().lockTimeout(Duration.ofSeconds(30)).mergeFileMaxLines(4_000_000L).build())
        .build()

    fun open(dir: Path, owner: String, name: String): Hg =
        Hg.open(dir, OpenOptions.defaults().environment(env).displayName("$owner/$name"))

    fun <T> withRepo(dir: Path, block: (Hg) -> T): T = open(dir, "o", "n").use(block)

    fun withSecret(dir: Path) {
        Hg.open(dir, OpenOptions.defaults().environment(env).scope(HgScope.INCLUDING_SECRET)).use { hg ->
            check(hg.scope().includesSecret())
        }
        open(dir, "o", "n").use { base -> base.includingSecret().use { s -> s.tip().call() } }
        open(dir, "o", "n").use { base -> base.includingSecretAndHidden().use { h -> h.tip().call() } }
    }

    fun isValid(dir: Path): Boolean = Hg.inspect(dir, env).status() == RepositoryInfo.Status.VALID

    fun init(dir: Path) {
        Hg.init().setDirectory(dir)
            .setInitialConfiguration(ServerFeatures.builder().lfs(true).build())
            .call().close()
    }

    fun tip(dir: Path): NodeId? = open(dir, "o", "n").use { it.tip().call() }.takeUnless { it.isZero }

    fun configure(dir: Path) {
        open(dir, "o", "n").use { hg ->
            val r = hg.configure()
                .setServerFeatures(ServerFeatures.builder().lfs(true).publishing(false).build())
                .setValue("lfs", "url", "null://")
                .unsetValue("ui", "foo")
                .call()
            println(r.changedKeys())
            val c = hg.config()
            val v: String? = c.get("ui", "username")
            val b = c.getBoolean("lfs", "disableusercache", false)
            println("$v $b ${c.getList("a", "b")}")
        }
    }
}
