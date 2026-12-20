package com.demo.upimesh;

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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Static guard: no logging statement in production code may pass a secret-bearing variable as an argument.
 * (Text inside string literals is ignored, so a message like "token expired" is fine; only code identifiers count.)
 */
class LogHygieneTest {

    private static final Pattern LOG_CALL = Pattern.compile("\\blog\\.(trace|debug|info|warn|error)\\s*\\((.*?)\\);", Pattern.DOTALL);
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"");
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(privateKey|secretId|roleId|vaultToken|adminToken|password|ciphertext|signature|pinHash|pin|payload|aesKey|material|presented)\\b",
            Pattern.CASE_INSENSITIVE);

    @Test
    void logging_statements_never_pass_secret_bearing_variables() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Paths.get("src/main/java"))) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(p);
                Matcher m = LOG_CALL.matcher(src);
                while (m.find()) {
                    String code = STRING_LITERAL.matcher(m.group(2)).replaceAll("\"\"");
                    Matcher bad = FORBIDDEN.matcher(code);
                    if (bad.find()) violations.add(p + ": log argument '" + bad.group() + "' in: " + m.group(0).replaceAll("\\s+", " "));
                }
            }
        }
        assertTrue(violations.isEmpty(), "secret-bearing values must not be logged:\n" + String.join("\n", violations));
    }
}
