package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class EvaluationMigrationInventoryTest {
    private static final Pattern VERSIONED_FILE = Pattern.compile("V(\\d+)__.+\\.sql");

    @Test
    void flywayMigrationVersionsAreUniqueAndContinuousThroughLatestFile() throws Exception {
        Path directory = Path.of("src/main/resources/db/migration");
        List<Integer> versions;
        try (Stream<Path> files = Files.list(directory)) {
            versions = files.map(path -> path.getFileName().toString())
                    .map(VERSIONED_FILE::matcher)
                    .filter(Matcher::matches)
                    .map(matcher -> Integer.parseInt(matcher.group(1)))
                    .sorted()
                    .toList();
        }

        assertThat(versions).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(1, 22).boxed().toList());
    }
}
