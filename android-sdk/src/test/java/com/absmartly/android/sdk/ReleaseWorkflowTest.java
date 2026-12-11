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
    // The exact command of each gate, as the stubs log their arguments: no task excluded or run
    // dry. The assembleRelease command also runs checkConsumerProguardRules.
    private static final String[] COMMANDS = {
            "-I .github/scripts/check_cross_sdk_scenarios.py",
            ":android-sdk:test --no-daemon --stacktrace",
            ":android-sdk:lint --no-daemon --stacktrace",
            ":android-sdk:assembleRelease :android-sdk:checkConsumerProguardRules --no-daemon --stacktrace",
            ":android-sdk:assembleDebugAndroidTest --no-daemon --stacktrace",
    };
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

    // The jobs of a workflow: the keys indented two spaces under "jobs:", quoted or not, with or
    // without a trailing comment.
    private static List<String> jobs(List<String> workflow) {
        final List<String> jobs = new ArrayList<>();
        boolean inJobs = false;
        for (final String line : workflow) {
            if (!line.startsWith(" ") && !line.trim().isEmpty()) inJobs = line.startsWith("jobs:");
            else if (inJobs && line.matches("  [^\\s#].*")) jobs.add(line.trim());
        }
        return jobs;
    }

    // The workflow is one job that calls the gates unconditionally, with its default shell, and
    // nothing before them reads a secret. Steps of one job run in order, so every later step runs
    // only after the gates passed.
    private static List<String> assertCallsTheGatesBeforeTheCredentials(String file) throws IOException {
        final List<String> workflow = lines(".github/workflows/" + file);
        assertTrue(file + " has other jobs, which do not wait for the gates: " + jobs(workflow), jobs(workflow).size() == 1);
        final List<String> beforeGates = upToTheGates(file, workflow);
        for (final String line : beforeGates) {
            assertTrue(file + " is conditional: " + line, !isCondition(line));
            assertTrue(file + " ignores a failure: " + line, !line.contains("continue-on-error"));
        }
        assertSecretsOnlyAfterTheGates(file);
        // Nor does a shell other than the default run the script.
        for (final String line : beforeGates) {
            assertTrue(file + " changes the shell: " + line, !line.trim().startsWith("shell:"));
        }
        assertTrue(file + " changes the default shell", firstLine(workflow, "defaults:") < 0);
        return workflow;
    }

    // Every expression that reads a secret, in any case and wherever it is written (a comment-like
    // line in a block value is still evaluated), belongs to a step after the gates step: the
    // nearest line above it at step indentation or less is that step's "- " line. A workflow- or
    // job-level env would reach the gates step too.
    private static void assertSecretsOnlyAfterTheGates(String file) throws IOException {
        final List<String> raw = Files.readAllLines(new File("../.github/workflows/" + file).toPath(), StandardCharsets.UTF_8);
        int gates = -1;
        for (int i = 0; i < raw.size(); i++) {
            if (raw.get(i).trim().equals(GATES_STEP)) gates = i;
        }
        assertTrue(file + " does not call " + GATES_SCRIPT, gates >= 0);
        final java.util.regex.Pattern secret = java.util.regex.Pattern.compile(
                "\\$\\{\\{[^}]*secrets", java.util.regex.Pattern.CASE_INSENSITIVE);
        for (int i = 0; i < raw.size(); i++) {
            if (!secret.matcher(raw.get(i)).find()) continue;
            int owner = i;
            while (owner >= 0) {
                final String line = raw.get(owner);
                final String key = line.trim();
                final int indent = line.length() - line.replaceFirst("^ +", "").length();
                if (!key.isEmpty() && !key.startsWith("#") && indent <= 6) break;
                owner--;
            }
            assertTrue(file + " reads a credential outside a step after the gates: " + raw.get(i),
                    owner > gates && raw.get(owner).startsWith("      - "));
        }
    }

    // Runs a copy of the gates script with stub gradlew and python3 that log their arguments and
    // fail on the gate whose command contains failOn; returns the exit status and the log.
    private static String[] runGates(File work, String failOn) throws Exception {
        final File root = new File(work, failOn.isEmpty() ? "pass" : failOn.replace(':', '_'));
        final File scripts = new File(root, ".github/scripts");
        final File bin = new File(root, "bin");
        assertTrue(scripts.mkdirs() && bin.mkdirs());
        final File script = new File(scripts, "artifact-gates.sh");
        Files.copy(new File("../" + GATES_SCRIPT).toPath(), script.toPath());
        assertTrue(script.setExecutable(true));
        final File log = new File(root, "gates.log");
        final String stub = "#!/bin/sh\necho \"$*\" >> '" + log.getAbsolutePath() + "'\n"
                + "case \"$*\" in *\"$FAIL_ON\"*) [ -n \"$FAIL_ON\" ] && exit 3;; esac\nexit 0\n";
        for (final File file : new File[] {new File(root, "gradlew"), new File(bin, "python3")}) {
            Files.write(file.toPath(), stub.getBytes(StandardCharsets.UTF_8));
            assertTrue(file.setExecutable(true));
        }
        final ProcessBuilder builder = new ProcessBuilder(script.getAbsolutePath()).directory(work)
                .redirectErrorStream(true).redirectOutput(new File(root, "out.log"));
        builder.environment().put("PATH", bin.getAbsolutePath() + File.pathSeparator + System.getenv("PATH"));
        builder.environment().put("FAIL_ON", failOn);
        final int status = builder.start().waitFor();
        final String calls = log.exists() ? new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8) : "";
        return new String[] {String.valueOf(status), calls};
    }

    // The script runs every gate in order when they pass, and fails at the first gate that fails,
    // running none after it.
    @Test
    public void theGatesScriptRunsEveryGateAndStopsAtTheFirstFailure() throws Exception {
        assertTrue(GATES_SCRIPT + " is not executable", new File("../" + GATES_SCRIPT).canExecute());
        final File work = Files.createTempDirectory("artifact-gates").toFile();
        try {
            assertGates(work);
        } finally {
            delete(work);
        }
    }

    private static void delete(File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) delete(child);
        }
        assertTrue("cannot delete " + file, file.delete());
    }

    private static void assertGates(File work) throws Exception {
        final String[] passed = runGates(work, "");
        assertTrue("the gates failed with stubs that pass: " + passed[1], passed[0].equals("0"));
        final String[] calls = passed[1].split("\n");
        assertTrue(GATES_SCRIPT + " runs other commands than the gates: " + passed[1], calls.length == COMMANDS.length);
        for (int i = 0; i < COMMANDS.length; i++) {
            assertTrue(GATES_SCRIPT + " runs " + calls[i] + " instead of " + COMMANDS[i], calls[i].equals(COMMANDS[i]));
        }
        int last = -1;
        for (final String gate : GATES) {
            final int at = passed[1].indexOf(gate);
            assertTrue(GATES_SCRIPT + " does not run " + gate + " in order: " + passed[1], at > last);
            last = at;
        }
        for (int failing = 0; failing < GATES.length; failing++) {
            final String[] failed = runGates(work, GATES[failing]);
            assertTrue(GATES_SCRIPT + " succeeds when " + GATES[failing] + " fails", !failed[0].equals("0"));
            for (int after = failing + 1; after < GATES.length; after++) {
                // A gate in the same command as the failing one (checkConsumerProguardRules with
                // assembleRelease) is not a gate after it.
                final boolean sameCommand = failed[1].contains(GATES[failing]) && lineOf(failed[1], GATES[failing]).contains(GATES[after]);
                assertTrue(GATES_SCRIPT + " runs " + GATES[after] + " after " + GATES[failing] + " failed",
                        sameCommand || !failed[1].contains(GATES[after]));
            }
        }
    }

    private static String lineOf(String text, String part) {
        for (final String line : text.split("\n")) {
            if (line.contains(part)) return line;
        }
        return "";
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
