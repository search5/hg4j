# Kotlin usage

hg4j is written in Java and its public API carries nullability annotations (`@Nullable`, JSpecify), so Kotlin sees
`T` and `T?` rather than platform types. Nothing special is required; this page shows the idioms that make the
API pleasant.

## A complete program

The program below was compiled with Kotlin 2.4 (`-Werror`) against the library classes and run.

```kotlin
import io.github.search5.hg4j.FileContent
import io.github.search5.hg4j.HgCursor
import io.github.search5.hg4j.HgProgressMonitor
import io.github.search5.hg4j.HgUser
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.model.Changeset
import io.github.search5.hg4j.model.MergeOutcome
import io.github.search5.hg4j.write.FileChange
import io.github.search5.hg4j.write.ParentSpec
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

fun describe(outcome: MergeOutcome): String = when (outcome) {
    is MergeOutcome.Created -> "created ${outcome.node()}"
    is MergeOutcome.Conflicted -> "${outcome.files().size} conflicted files"
    is MergeOutcome.NoChange -> "nothing to merge"
}

fun main() {
    val dir = Files.createTempDirectory("hg4j-kotlin")
    Hg.init().setDirectory(dir.resolve("repo")).call().use { hg ->
        hg.commit()
            .setParent(ParentSpec.Root())
            .setUser(HgUser("Ada <ada@example.org>"))
            .setMessage("Add README")
            .addChange(FileChange.Put("README", FileContent.of("hello\n".toByteArray()), null))
            .call()

        // use {} closes the cursor; toBoundedList stops after 20 items (toList() would read everything)
        val recent: List<Changeset> = hg.log().setStart(hg.tip().call()).call().use { it.toBoundedList(20) }
        recent.forEach { println("${it.node().toShortHex(12)} ${it.description()}") }

        // a lambda is a valid HgProgressMonitor because only isCancelled is abstract
        val cancelled = AtomicBoolean(false)
        val monitor = HgProgressMonitor { cancelled.get() }
        println("monitor cancelled: ${monitor.isCancelled}")

        println(describe(MergeOutcome.NoChange()))
        println(HgCursor.of(listOf(1, 2, 3)).use { it.toBoundedList(2) })
    }
}
```

Output (the node differs on every run):

```text
977b1e066bb0 Add README
monitor cancelled: false
nothing to merge
[1, 2]
```

## Idioms

| Need | Write |
|---|---|
| Close a handle or cursor | `Hg.open(dir).use { hg -> ... }` and `cursor.use { ... }`; both are `AutoCloseable` |
| Collect a bounded number of items | `cursor.use { it.toBoundedList(20) }` |
| Callback interfaces | pass a lambda: `HgProgressMonitor { cancelled.get() }`, `HgEventListener`, `HgHook`, `AddressChecker`, `Signer` are functional interfaces |
| Result variants | a `when` over the sealed type with `is`: `MergeOutcome`, `GraftOutcome`, `RevisionSelector`, `ParentSpec`, `FileChange`, `TreeEntry` |
| Records | call the accessors as methods (`outcome.node()`, as in the program above) |
| Optional values | `@Nullable` values are `T?`; handle them with `?.` and `?:` |

## Notes

* **Do not call `toList()` on a cursor.** Kotlin's `Iterable.toList()` extension reads everything without a limit;
  `toBoundedList(max)` has a different name for that reason.
* **Command objects run once.** A second `call()` or a setter after the run throws `IllegalStateException`, as in
  Java.
* **Checked exceptions.** Kotlin has none, so nothing forces you to catch `HgException`; see
  [Errors](errors.md) for what each call can throw.
* **Threads and coroutines.** A handle is confined to one thread. Do not move one across suspension points that can
  resume on a different thread; open a handle inside the coroutine that uses it (see
  [Concurrency](operations.md)).
