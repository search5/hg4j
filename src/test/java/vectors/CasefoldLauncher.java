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
package vectors;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Launcher that runs the tests inside a container without Gradle (used by {@code scripts/casefold/run.sh}).
 * <p>
 * Arguments: {@code <log file> <shard index> <shard count> <tag expression> [class name regex]}. Test classes that match the tag
 * expression and the optional regex are sorted by name and distributed round-robin over the shards; this process runs one shard.
 * The log file receives one line per class ({@code CLASS}) and one entry per failure or skip, each starting with a keyword
 * ({@code FAIL}, {@code ABORT}, {@code SKIP}), and ends with a {@code DONE} summary of the counts.
 */
public final class CasefoldLauncher {
    private CasefoldLauncher() {}

    public static void main(String[] args) throws IOException {
        Path log = Path.of(args[0]);
        int shard = Integer.parseInt(args[1]);
        int shards = Integer.parseInt(args[2]);
        String tags = args[3];
        Pattern only = Pattern.compile(args.length > 4 ? args[4] : ".*");
        Launcher launcher = LauncherFactory.create();
        TestPlan all = launcher.discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClasspathRoots(Set.of(Path.of(System.getProperty("hg4j.test.classes")))))
                .filters(TagFilter.includeTags(tags)).build());
        Set<String> classes = new TreeSet<>();
        for (TestIdentifier root : all.getRoots()) {
            for (TestIdentifier c : all.getChildren(root)) {
                if (c.getSource().orElse(null) instanceof ClassSource s && only.matcher(s.getClassName()).find()) {
                    classes.add(s.getClassName());
                }
            }
        }
        List<String> mine = new ArrayList<>();
        int i = 0;
        for (String c : classes) {
            if (i++ % shards == shard) {
                mine.add(c);
            }
        }
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicInteger aborted = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        for (String name : mine) {
            write(log, "CLASS " + name);
            launcher.execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(name))
                    .filters(TagFilter.includeTags(tags)).build(), new TestExecutionListener() {
                @Override
                public void executionSkipped(TestIdentifier id, String reason) {
                    skipped.incrementAndGet();
                    write(log, "SKIP " + name + " " + id.getDisplayName() + " : " + reason);
                }

                @Override
                public void executionFinished(TestIdentifier id, TestExecutionResult r) {
                    switch (r.getStatus()) {
                        case SUCCESSFUL -> {
                            if (id.isTest()) {
                                ok.incrementAndGet();
                            }
                        }
                        case ABORTED -> {
                            aborted.incrementAndGet();
                            write(log, "ABORT " + name + " " + id.getDisplayName() + " : "
                                    + r.getThrowable().map(Throwable::toString).orElse(""));
                        }
                        case FAILED -> {
                            failed.incrementAndGet();
                            StringWriter s = new StringWriter();
                            r.getThrowable().ifPresent(t -> t.printStackTrace(new PrintWriter(s)));
                            String text = s.toString();
                            write(log, "FAIL " + name + " " + id.getDisplayName() + "\n"
                                    + text.substring(0, Math.min(text.length(), 5000)));
                        }
                    }
                }
            });
        }
        write(log, "DONE classes=" + mine.size() + " ok=" + ok + " failed=" + failed + " aborted=" + aborted + " skipped=" + skipped);
        System.exit(0);
    }

    private static synchronized void write(Path log, String line) {
        try {
            Files.writeString(log, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
