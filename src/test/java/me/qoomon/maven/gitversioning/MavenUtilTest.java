package me.qoomon.maven.gitversioning;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class MavenUtilTest {

    @TempDir
    Path dir;

    @Test
    void writeAtomically_leavesAnIdenticalFileUntouched() throws Exception {
        File pom = dir.resolve("pom.xml").toFile();
        Files.write(pom.toPath(), "<project/>".getBytes(UTF_8));
        long before = Files.getLastModifiedTime(pom.toPath()).toMillis() - 10_000;
        Files.setLastModifiedTime(pom.toPath(), java.nio.file.attribute.FileTime.fromMillis(before));

        MavenUtil.writeAtomically(pom, "<project/>".getBytes(UTF_8));

        assertThat(Files.getLastModifiedTime(pom.toPath()).toMillis()).isEqualTo(before);
    }

    @Test
    void writeAtomically_replacesContentAndLeavesNoTempFiles() throws Exception {
        File pom = dir.resolve("pom.xml").toFile();
        Files.write(pom.toPath(), "<old/>".getBytes(UTF_8));

        MavenUtil.writeAtomically(pom, "<new/>".getBytes(UTF_8));

        assertThat(new String(Files.readAllBytes(pom.toPath()), UTF_8)).isEqualTo("<new/>");
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertThat(files).containsExactly(pom.toPath());
        }
    }

    // Parallel Maven runs in one checkout all rewrite the same poms; a reader must never see a partial file.
    @Test
    void concurrentWritersNeverExposeAPartialFile() throws Exception {
        File pom = dir.resolve("pom.xml").toFile();
        byte[] a = ("<project>" + "a".repeat(200_000) + "</project>").getBytes(UTF_8);
        byte[] b = ("<project>" + "b".repeat(200_000) + "</project>").getBytes(UTF_8);
        MavenUtil.writeAtomically(pom, a);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean stop = new AtomicBoolean();
        List<Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            byte[] content = i % 2 == 0 ? a : b;
            tasks.add(pool.submit(() -> {
                start.await();
                for (int n = 0; n < 200; n++) {
                    MavenUtil.writeAtomically(pom, content);
                }
                return null;
            }));
        }
        List<String> torn = new ArrayList<>();
        Future<?> reader = pool.submit(() -> {
            start.await();
            while (!stop.get()) {
                byte[] read = Files.readAllBytes(pom.toPath());
                if (!java.util.Arrays.equals(read, a) && !java.util.Arrays.equals(read, b)) {
                    torn.add(read.length + " bytes");
                }
            }
            return null;
        });

        start.countDown();
        for (Future<?> task : tasks) {
            task.get(60, TimeUnit.SECONDS);
        }
        stop.set(true);
        reader.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(torn).isEmpty();
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertThat(files).containsExactly(pom.toPath());
        }
    }
}
