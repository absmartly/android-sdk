package com.absmartly.android.sdk;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * Pins the artifact gates: one composite action runs them all unconditionally, and the PR and
 * release workflows both run it unconditionally, the release workflow before it imports any
 * credential.
 */
public class ReleaseWorkflowTest {
    private static final String GATES_STEP = "uses: ./.github/actions/artifact-gates";
    private static final String[] GATES = {
            "check_cross_sdk_scenarios.py", ":android-sdk:test", ":android-sdk:lint",
            ":android-sdk:assembleRelease", ":android-sdk:checkConsumerProguardRules",
            ":android-sdk:assembleDebugAndroidTest",
    };

    // The file without its comment lines, so a commented-out step does not count.
    private static List<String> lines(String path) throws IOException {
        final List<String> lines = new ArrayList<>();
        for (final String line : Files.readAllLines(new File("../" + path).toPath(), StandardCharsets.UTF_8)) {
            if (!line.trim().startsWith("#")) lines.add(line);
        }
        return lines;
    }

    private static int firstLine(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) return i;
        }
        return -1;
    }

    // The lines from the start of the workflow to the end of the step that runs the gates.
    private static List<String> upToTheGates(String file, List<String> lines) {
        final int gates = firstLine(lines, GATES_STEP);
        assertTrue(file + " does not run the gates", gates >= 0);
        int end = gates + 1;
        // The step ends where a line is no longer indented under it (a blank line, a comment or
        // the next step).
        while (end < lines.size() && lines.get(end).startsWith("        ")) end++;
        return lines.subList(0, end);
    }

    // Neither an "if:" key, at any indentation, on a step or a job, nor continue-on-error, which
    // could skip a gate or ignore its failure.
    private static void assertUnconditional(String file, List<String> lines) {
        for (final String line : lines) {
            final String key = line.trim();
            assertTrue(file + " is conditional: " + line, !key.startsWith("if:") && !key.startsWith("- if:"));
            assertTrue(file + " ignores a failure: " + line, !key.contains("continue-on-error"));
        }
    }

    @Test
    public void theGatesActionRunsEveryGateUnconditionally() throws IOException {
        final List<String> action = lines(".github/actions/artifact-gates/action.yml");
        assertUnconditional("artifact-gates", action);
        // Nor does a gate command ignore its own failure.
        for (final String line : action) {
            assertTrue("artifact-gates ignores a failure: " + line, !line.replace(" ", "").contains("||true"));
        }
        for (final String gate : GATES) {
            assertTrue("artifact-gates does not run " + gate, firstLine(action, gate) >= 0);
        }
    }

    @Test
    public void thePrWorkflowRunsTheGates() throws IOException {
        assertUnconditional("android-ci.yml", upToTheGates("android-ci.yml", lines(".github/workflows/android-ci.yml")));
    }

    @Test
    public void thePublishWorkflowRunsTheGatesBeforeTheCredentials() throws IOException {
        final List<String> publish = lines(".github/workflows/publish.yml");
        final List<String> beforeGates = upToTheGates("publish.yml", publish);
        assertUnconditional("publish.yml", beforeGates);
        assertTrue("publish.yml imports the signing key before the gates", firstLine(beforeGates, "secrets.") < 0);
        assertTrue("publish.yml imports no signing key", firstLine(publish, "SECRET_FILE_DATA") >= beforeGates.size());
        assertTrue("publish.yml publishes nothing",
                firstLine(publish, "publishReleasePublicationToSonatypeRepository") >= beforeGates.size());
    }
}
