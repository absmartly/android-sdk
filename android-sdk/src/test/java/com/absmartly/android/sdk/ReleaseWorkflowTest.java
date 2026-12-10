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

    // An "if" key, quoted or not, at any indentation, on a step or a job.
    private static boolean isCondition(String line) {
        final String key = line.trim().replaceFirst("^- ", "").replaceAll("^[\"']if[\"']", "if");
        return key.startsWith("if:");
    }

    // Whether the step with this name has a condition or ignores its failure.
    private static boolean stepIsConditional(List<String> lines, String name) {
        final int start = firstLine(lines, "- name: " + name);
        assertTrue("no step " + name, start >= 0);
        int end = start + 1;
        while (end < lines.size() && lines.get(end).startsWith("        ")) end++;
        for (final String line : lines.subList(start, end)) {
            if (isCondition(line) || line.contains("continue-on-error")) return true;
        }
        return false;
    }

    // Neither an "if" key nor continue-on-error, which could skip a gate or ignore its failure.
    private static void assertUnconditional(String file, List<String> lines) {
        for (final String line : lines) {
            assertTrue(file + " is conditional: " + line, !isCondition(line));
            assertTrue(file + " ignores a failure: " + line, !line.contains("continue-on-error"));
        }
    }

    @Test
    public void theGatesActionRunsEveryGateUnconditionally() throws IOException {
        final List<String> action = lines(".github/actions/artifact-gates/action.yml");
        assertUnconditional("artifact-gates", action);
        // Each gate is one command whose exit status is the step's: no "||", ";", "&" or "exit",
        // and no shell option that ignores a failure.
        for (final String line : action) {
            final String key = line.trim();
            if (!key.startsWith("run:")) continue;
            final String command = key.substring("run:".length()).trim();
            assertTrue("artifact-gates ignores a failure: " + line, command.matches("[\\w./:\\- ]+")
                    && !command.contains("exit"));
        }
        assertTrue("artifact-gates changes the shell", firstLine(action, "set +e") < 0);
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
        // Nor may the signing or the publication run when a gate failed.
        assertTrue("publish.yml may sign after a failure", !stepIsConditional(publish, "Import signing key"));
        assertTrue("publish.yml may publish after a failure", !stepIsConditional(publish, "Publish release"));
        assertTrue("publish.yml imports the signing key before the gates", firstLine(beforeGates, "secrets.") < 0);
        assertTrue("publish.yml imports no signing key", firstLine(publish, "SECRET_FILE_DATA") >= beforeGates.size());
        assertTrue("publish.yml publishes nothing",
                firstLine(publish, "publishReleasePublicationToSonatypeRepository") >= beforeGates.size());
    }
}
