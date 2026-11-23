package com.trading.scanner.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Project rule 11 (no silent failure): a catch block in production code may not be empty or comment-only.
 * It must log, rethrow, or return/assign something. The only exception is a deliberate parse-fallback chain,
 * marked with a comment that starts with "intentional:" and says why.
 */
class NoSilentCatchTest {

    // catch (...) { <only whitespace and comments> }
    private static final Pattern EMPTY_CATCH = Pattern.compile(
            "catch\\s*\\([^)]*\\)\\s*\\{((?:\\s|//[^\\n]*|/\\*.*?\\*/)*)\\}", Pattern.DOTALL);

    static List<String> violations(String source, String fileName) {
        List<String> found = new ArrayList<>();
        Matcher m = EMPTY_CATCH.matcher(source);
        while (m.find()) {
            if (!m.group(1).contains("intentional:")) {
                int line = (int) source.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1;
                found.add(fileName + ":" + line);
            }
        }
        return found;
    }

    @Test
    @DisplayName("GIVEN production sources WHEN scanned THEN no empty or comment-only catch block exists without an 'intentional:' reason")
    void noSilentCatchInProductionCode() throws IOException {
        Path root = Paths.get("src/main/java");
        List<String> all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                all.addAll(violations(Files.readString(p), root.relativize(p).toString()));
            }
        }
        assertThat(all).as("silent catch blocks (log, rethrow, or mark 'intentional: <reason>')").isEmpty();
    }

    @Test
    @DisplayName("GIVEN the scanner WHEN fed an empty catch THEN it is detected; a logging or 'intentional:' catch is not")
    void scannerDetectsEmptyCatch() {
        assertThat(violations("try { x(); } catch (Exception ignored) { }", "A.java")).hasSize(1);
        assertThat(violations("try { x(); } catch (Exception e) {\n // ignore\n }", "A.java")).hasSize(1);
        assertThat(violations("try { x(); } catch (Exception e) {}", "A.java")).hasSize(1);
        assertThat(violations("try { x(); } catch (Exception e) { log.warn(\"x\"); }", "A.java")).isEmpty();
        assertThat(violations("try { x(); } catch (Exception e) {\n // intentional: format fallback\n }", "A.java")).isEmpty();
    }
}
