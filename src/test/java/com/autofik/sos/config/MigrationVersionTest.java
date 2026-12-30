package com.autofik.sos.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** Flyway refuses to boot on a repeated version, and the test profile runs with Flyway off. */
class MigrationVersionTest {

  @Test
  void everyMigrationVersionIsUnique() throws IOException {
    List<String> versions =
        Arrays.stream(
                new PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__*.sql"))
            .map(r -> r.getFilename().split("__")[0])
            .toList();

    assertThat(versions).isNotEmpty().doesNotHaveDuplicates();
  }
}
