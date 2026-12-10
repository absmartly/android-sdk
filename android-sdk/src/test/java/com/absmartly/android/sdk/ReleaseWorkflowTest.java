package com.absmartly.android.sdk;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;

/** Pins the release workflow's pre-signing artifact gates and their unconditional execution. */
public class ReleaseWorkflowTest {
    private static final String[] GATES = {
            "check_cross_sdk_scenarios.py", ":android-sdk:test", ":android-sdk:lint",
            ":android-sdk:assembleRelease", ":android-sdk:checkConsumerProguardRules",
            ":android-sdk:assembleDebugAndroidTest",
    };

    private static List<String> lines(String workflow) throws IOException {
        return Files.readAllLines(new File("../.github/workflows/" + workflow).toPath(), StandardCharsets.UTF_8);
    }

    private static int firstLine(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) return i;
        }
        return -1;
    }

    private static String step(List<String> lines, String name) {
        final int start = firstLine(lines, "- name: " + name);
        assertTrue("workflow has no step " + name, start >= 0);
        final StringBuilder body = new StringBuilder();
        for (int i = start + 1; i < lines.size(); i++) {
            if (lines.get(i).startsWith("      - name:")) break;
            body.append(lines.get(i)).append('\n');
        }
        return body.toString();
    }

    // An "if:" key at any indentation, on the step or on a job, can skip the step.
    private static boolean isCondition(String line) {
        final String key = line.trim();
        return key.startsWith("if:") || key.startsWith("- if:");
    }

    private static void assertRunsUnconditionally(List<String> lines, String stepName, String command) {
        final String body = step(lines, stepName);
        for (final String line : body.split("\n")) {
            assertTrue(stepName + " is conditional: " + line, !isCondition(line));
        }
        for (final String line : lines) {
            assertTrue("a job is conditional: " + line, !(line.startsWith("    if:")));
        }
        assertTrue(stepName + " does not run " + command, body.contains(command));
    }

    @Test
    public void thePrWorkflowRunsTheGates() throws IOException {
        final List<String> ci = lines("android-ci.yml");
        assertRunsUnconditionally(ci, "Check the vendored cross-SDK scenarios", "check_cross_sdk_scenarios.py");
        assertRunsUnconditionally(ci, "Run unit tests", ":android-sdk:test");
        assertRunsUnconditionally(ci, "Run Android lint", ":android-sdk:lint");
        assertRunsUnconditionally(ci, "Assemble release and check its consumer R8 rules", ":android-sdk:assembleRelease");
        assertRunsUnconditionally(ci, "Assemble instrumented test APK", ":android-sdk:assembleDebugAndroidTest");
    }

    @Test
    public void thePublishWorkflowRunsTheGatesBeforeTheCredentials() throws IOException {
        final List<String> publish = lines("publish.yml");
        final int signingKey = firstLine(publish, "SECRET_FILE_DATA");
        final int publication = firstLine(publish, "publishReleasePublicationToSonatypeRepository");
        assertTrue("publish.yml imports no signing key", signingKey >= 0);
        assertTrue("publish.yml publishes nothing", publication >= 0);
        final List<String> missing = new ArrayList<>();
        for (final String gate : GATES) {
            final int line = firstLine(publish, gate);
            if (line < 0 || line > signingKey || line > publication) missing.add(gate);
        }
        assertTrue("publish.yml does not run these before the credentials: " + missing, missing.isEmpty());
        assertRunsUnconditionally(publish, "Run Android lint", ":android-sdk:lint");
    }

    @Test
    public void thePrLintStepIsUnconditional() throws IOException {
        assertRunsUnconditionally(lines("android-ci.yml"), "Run Android lint", ":android-sdk:lint");
    }
}
