package com.absmartly.android.sdk;

import org.junit.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Pins the artifact gates: one shared script runs them all and stops at the first failure, and
 * the PR and release workflows both run it unconditionally before any credential is read.
 */
public class ReleaseWorkflowTest {
    private static final String GATES_SCRIPT = ".github/scripts/artifact-gates.sh";
    // Each gate's exact command, in order, as the stubs log their arguments.
    private static final String[] COMMANDS = {
            "-I .github/scripts/check_cross_sdk_scenarios.py",
            ":android-sdk:test --no-daemon --stacktrace",
            ":android-sdk:lint --no-daemon --stacktrace",
            ":android-sdk:assembleRelease :android-sdk:checkConsumerProguardRules --no-daemon --stacktrace",
            ":android-sdk:assembleDebugAndroidTest --no-daemon --stacktrace",
    };
    // The only keys the gates step may have: no if, continue-on-error, shell or working-directory.
    private static final List<String> GATES_STEP_KEYS = Arrays.asList("name", "env", "run");

    // The repository this test belongs to, found from the module directory Gradle runs it in, so
    // a .github directory outside the checkout is never read.
    private static File root() throws IOException {
        for (File dir = new File("").getCanonicalFile(); dir != null; dir = dir.getParentFile()) {
            if (new File(dir, "settings.gradle").isFile() && new File(dir, GATES_SCRIPT).isFile()) return dir;
        }
        throw new AssertionError("no repository root above " + new File("").getCanonicalPath());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> workflow(String file) throws IOException {
        try (Reader reader = Files.newBufferedReader(new File(root(), ".github/workflows/" + file).toPath(),
                StandardCharsets.UTF_8)) {
            return (Map<String, Object>) new Yaml().load(reader);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(Map<String, Object> job) {
        return (List<Map<String, Object>>) job.get("steps");
    }

    private static boolean namesSecrets(Object value) {
        return new Yaml().dump(value).toLowerCase(Locale.ROOT).contains("secrets");
    }

    private static boolean isConditional(Map<String, Object> node) {
        return node.containsKey("if") || node.containsKey("continue-on-error");
    }

    // The workflow is one job, without a condition, a default shell or a secret outside the steps,
    // that runs the gates step unconditionally, with nothing but a name, env and the script, and
    // reads no secret up to and including it. Steps of one job run in order, so a later step runs
    // only after the gates passed. Returns the job's steps and the index of the gates step.
    @SuppressWarnings("unchecked")
    private static Object[] assertRunsTheGatesBeforeAnyCredential(String file) throws IOException {
        final Map<String, Object> workflow = workflow(file);
        assertFalse(file + " sets a default shell", workflow.containsKey("defaults"));
        assertFalse(file + " has a workflow-level env", workflow.containsKey("env"));
        final Map<String, Object> jobs = (Map<String, Object>) workflow.get("jobs");
        assertEquals(file + " has other jobs, which do not wait for the gates: " + jobs.keySet(), 1, jobs.size());
        final Map<String, Object> job = (Map<String, Object>) jobs.values().iterator().next();
        assertFalse(file + " runs its job conditionally", isConditional(job));
        assertFalse(file + " sets a default shell", job.containsKey("defaults"));
        for (final Map.Entry<String, Object> key : job.entrySet()) {
            assertTrue(file + " reads a credential in its job's " + key.getKey(),
                    key.getKey().equals("steps") || !namesSecrets(key.getValue()));
        }
        final List<Map<String, Object>> steps = steps(job);
        int gates = -1;
        for (int i = 0; i < steps.size(); i++) {
            final Object run = steps.get(i).get("run");
            if (run != null && run.toString().contains("artifact-gates")) {
                assertEquals(file + " runs the gates more than once", -1, gates);
                gates = i;
            }
        }
        assertTrue(file + " does not run " + GATES_SCRIPT, gates >= 0);
        final Map<String, Object> step = steps.get(gates);
        assertEquals(file + " does not run the gates script alone", GATES_SCRIPT, step.get("run").toString().trim());
        assertTrue(file + " gives the gates step other keys than " + GATES_STEP_KEYS + ": " + step.keySet(),
                GATES_STEP_KEYS.containsAll(step.keySet()));
        for (int i = 0; i <= gates; i++) {
            assertFalse(file + " runs a step up to the gates conditionally: " + steps.get(i), isConditional(steps.get(i)));
            assertFalse(file + " reads a credential up to the gates: " + steps.get(i), namesSecrets(steps.get(i)));
        }
        // A conditional step after the gates may run when a gate failed, so it reads no secret.
        for (final Map<String, Object> later : steps.subList(gates + 1, steps.size())) {
            assertFalse(file + " may read a credential after a failed gate: " + later,
                    isConditional(later) && namesSecrets(later));
        }
        return new Object[] {steps, gates};
    }

    @Test
    public void thePrWorkflowRunsTheGatesUnconditionally() throws IOException {
        assertRunsTheGatesBeforeAnyCredential("android-ci.yml");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void thePublishWorkflowRunsTheGatesBeforeTheCredentials() throws IOException {
        final Object[] found = assertRunsTheGatesBeforeAnyCredential("publish.yml");
        final List<Map<String, Object>> steps = (List<Map<String, Object>>) found[0];
        final int gates = (Integer) found[1];
        int signing = -1;
        int publication = -1;
        for (int i = 0; i < steps.size(); i++) {
            final String step = new Yaml().dump(steps.get(i));
            if (step.contains("SECRET_FILE_DATA")) signing = i;
            if (step.contains("publishReleasePublicationToSonatypeRepository")) publication = i;
        }
        assertTrue("publish.yml imports no signing key", signing >= 0);
        assertTrue("publish.yml publishes nothing", publication >= 0);
        assertTrue("publish.yml signs or publishes before the gates", signing > gates && publication > gates);
        // Nor may the signing or the publication run when a gate failed.
        assertFalse("publish.yml may sign after a failure", isConditional(steps.get(signing)));
        assertFalse("publish.yml may publish after a failure", isConditional(steps.get(publication)));
    }

    // Runs a copy of the gates script with stub gradlew and python3 that log their arguments and
    // fail on the command failOn; returns the exit status and the logged commands.
    private static Object[] runGates(File work, int failOn) throws Exception {
        final File root = new File(work, String.valueOf(failOn));
        final File scripts = new File(root, ".github/scripts");
        final File bin = new File(root, "bin");
        assertTrue(scripts.mkdirs() && bin.mkdirs());
        final File script = new File(scripts, "artifact-gates.sh");
        Files.copy(new File(root(), GATES_SCRIPT).toPath(), script.toPath());
        assertTrue(script.setExecutable(true));
        final File log = new File(root, "gates.log");
        final String stub = "#!/bin/sh\necho \"$*\" >> '" + log.getAbsolutePath() + "'\n"
                + "[ \"$*\" = \"$FAIL_ON\" ] && exit 3\nexit 0\n";
        for (final File file : new File[] {new File(root, "gradlew"), new File(bin, "python3")}) {
            Files.write(file.toPath(), stub.getBytes(StandardCharsets.UTF_8));
            assertTrue(file.setExecutable(true));
        }
        final ProcessBuilder builder = new ProcessBuilder(script.getAbsolutePath()).directory(work)
                .redirectErrorStream(true).redirectOutput(new File(root, "out.log"));
        builder.environment().put("PATH", bin.getAbsolutePath() + File.pathSeparator + System.getenv("PATH"));
        builder.environment().put("FAIL_ON", failOn < 0 ? "" : COMMANDS[failOn]);
        final int status = builder.start().waitFor();
        final List<String> calls = log.exists() ? Files.readAllLines(log.toPath(), StandardCharsets.UTF_8)
                : Arrays.<String>asList();
        return new Object[] {status, calls};
    }

    // The script runs every gate's exact command in order when they pass, and fails at the first
    // gate that fails, running none after it.
    @Test
    @SuppressWarnings("unchecked")
    public void theGatesScriptRunsEveryGateAndStopsAtTheFirstFailure() throws Exception {
        assertTrue(GATES_SCRIPT + " is not executable", new File(root(), GATES_SCRIPT).canExecute());
        final File work = Files.createTempDirectory("artifact-gates").toFile();
        try {
            for (int failOn = -1; failOn < COMMANDS.length; failOn++) {
                final Object[] run = runGates(work, failOn);
                final List<String> expected = Arrays.asList(COMMANDS).subList(0, failOn < 0 ? COMMANDS.length : failOn + 1);
                assertEquals(GATES_SCRIPT + " ran other commands" + (failOn < 0 ? "" : " when " + COMMANDS[failOn] + " failed"),
                        expected, run[1]);
                if (failOn < 0) {
                    assertEquals("the gates failed with stubs that pass", 0, run[0]);
                } else {
                    assertNotNull(run[0]);
                    assertTrue(GATES_SCRIPT + " succeeds when " + COMMANDS[failOn] + " fails", (Integer) run[0] != 0);
                }
            }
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
}
