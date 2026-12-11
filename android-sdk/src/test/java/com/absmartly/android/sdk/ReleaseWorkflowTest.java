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
 * Pins the artifact gates: one shared script runs them all and stops at the first failure, and
 * the PR and release workflows both call it unconditionally before any credential is imported.
 */
public class ReleaseWorkflowTest {
    private static final String GATES_SCRIPT = ".github/scripts/artifact-gates.sh";
    private static final String GATES_STEP = "run: " + GATES_SCRIPT;
    private static final String[] GATES = {
            "check_cross_sdk_scenarios.py", ":android-sdk:test", ":android-sdk:lint",
            ":android-sdk:assembleRelease", ":android-sdk:checkConsumerProguardRules",
            ":android-sdk:assembleDebugAndroidTest",
    };

    // The file without its comment lines, so a commented-out step or gate does not count.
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

    // The lines from the start of the workflow to the end of the step that calls the gates.
    private static List<String> upToTheGates(String file, List<String> lines) {
        final int gates = firstLine(lines, GATES_STEP);
        assertTrue(file + " does not call " + GATES_SCRIPT, gates >= 0);
        assertTrue(file + " ignores the result of " + GATES_SCRIPT,
                lines.get(gates).trim().equals(GATES_STEP));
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

    // The workflow calls the gates unconditionally, and nothing before them reads a secret.
    private static List<String> assertCallsTheGatesBeforeTheCredentials(String file) throws IOException {
        final List<String> workflow = lines(".github/workflows/" + file);
        final List<String> beforeGates = upToTheGates(file, workflow);
        for (final String line : beforeGates) {
            assertTrue(file + " is conditional: " + line, !isCondition(line));
            assertTrue(file + " ignores a failure: " + line, !line.contains("continue-on-error"));
        }
        assertTrue(file + " reads a credential before the gates", firstLine(beforeGates, "secrets.") < 0);
        return workflow;
    }

    @Test
    public void theGatesScriptRunsEveryGateAndStopsAtTheFirstFailure() throws IOException {
        assertTrue(GATES_SCRIPT + " is not executable", new File("../" + GATES_SCRIPT).canExecute());
        final List<String> script = lines(GATES_SCRIPT);
        assertTrue(GATES_SCRIPT + " does not stop at a failure", firstLine(script, "set -euo pipefail") >= 0);
        // Nothing turns a failed gate into a success or skips the gates after it.
        for (final String line : script) {
            for (final String escape : new String[] {"||", "&", ";", "exit", "return", "trap", "set +", "if "}) {
                assertTrue(GATES_SCRIPT + " ignores a failure: " + line, !line.contains(escape));
            }
        }
        for (final String gate : GATES) {
            assertTrue(GATES_SCRIPT + " does not run " + gate, firstLine(script, gate) >= 0);
        }
    }

    @Test
    public void thePrWorkflowCallsTheGatesBeforeAnyCredential() throws IOException {
        assertCallsTheGatesBeforeTheCredentials("android-ci.yml");
    }

    @Test
    public void thePublishWorkflowCallsTheGatesBeforeTheCredentialImport() throws IOException {
        final List<String> publish = assertCallsTheGatesBeforeTheCredentials("publish.yml");
        final int gates = firstLine(publish, GATES_STEP);
        final int signingKey = firstLine(publish, "SECRET_FILE_DATA");
        final int publication = firstLine(publish, "publishReleasePublicationToSonatypeRepository");
        assertTrue("publish.yml imports no signing key", signingKey >= 0);
        assertTrue("publish.yml publishes nothing", publication >= 0);
        assertTrue("publish.yml imports the signing key before the gates", gates < signingKey && gates < publication);
        // Nor may the signing or the publication run when a gate failed.
        assertTrue("publish.yml may sign after a failure", !stepIsConditional(publish, "Import signing key"));
        assertTrue("publish.yml may publish after a failure", !stepIsConditional(publish, "Publish release"));
    }
}
