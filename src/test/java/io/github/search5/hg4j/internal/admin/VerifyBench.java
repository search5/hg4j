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
package io.github.search5.hg4j.internal.admin;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.VerifyReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 큰 저장소의 verify 를 재는 실행 파일(시험이 아님). 사용: {@code VerifyBench 저장소 [lockless]}. 요약 한 줄을 출력하고
 * (환경 변수 {@code VERIFY_OUT} 이 있으면 그 파일에도 덧붙임) 오류가 있으면 종료 코드 1. 저장소를 바꾸지 않으려면 {@code lockless} 를 준다.
 */
public final class VerifyBench {
    private VerifyBench() {}

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        try (Hg hg = Hg.open(Path.of(a[0]))) {
            VerifyReport r = hg.verify().setLockless(a.length > 1 && a[1].equals("lockless")).setMaxKeptProblems(20).call();
            String line = "ok=" + r.ok() + " errors=" + r.errorCount() + " warnings=" + r.warningCount() + " changesets=" + r.changesets()
                    + " fileRevisions=" + r.fileRevisions() + " files=" + r.files() + " kept=" + r.problems().size() + " truncated="
                    + r.problemsTruncated() + " elapsed_s=" + (System.nanoTime() - t0) / 1_000_000_000.0;
            System.out.println(line);
            String out = System.getenv("VERIFY_OUT");
            if (out != null) {
                Files.writeString(Path.of(out), a[0] + " " + line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            if (!r.ok()) {
                System.exit(1);
            }
        }
    }
}
