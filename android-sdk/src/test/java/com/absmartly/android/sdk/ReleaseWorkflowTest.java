package com.absmartly.android.sdk;

import androidx.annotation.Nullable;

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
import static org.junit.Assert.assertNull;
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
        // The gates build the version that is published: one step sets VERSION_NAME from the tag
        // for the rest of the job, before the gates, and nothing else sets or changes it.
        int versions = -1;
        for (int i = 0; i < steps.size(); i++) {
            final String step = new Yaml().dump(steps.get(i));
            if (step.contains("GITHUB_ENV") && step.contains("VERSION_NAME")) {
                assertEquals("publish.yml sets VERSION_NAME more than once", -1, versions);
                versions = i;
            }
            final Object env = steps.get(i).get("env");
            assertFalse("publish.yml overrides VERSION_NAME in a step: " + steps.get(i),
                    env instanceof Map && ((Map<String, Object>) env).containsKey("VERSION_NAME"));
        }
        assertTrue("publish.yml does not set VERSION_NAME before the gates", versions >= 0 && versions < gates);
        final String setVersion = steps.get(versions).get("run").toString();
        assertTrue("publish.yml does not take VERSION_NAME from the tag: " + setVersion,
                setVersion.contains("${GITHUB_REF_NAME#v}") && setVersion.contains("VERSION_NAME=$version"));
        // A SemVer 2.0 release tag (no build metadata, no SNAPSHOT) exports its version; any other
        // tag fails the step and exports nothing.
        for (final String tag : new String[] {"v1.0.0", "v0.0.0", "v10.20.30", "v1.0.0-rc.1", "v1.0.0-0",
                "v1.0.0-0a", "v1.0.0-alpha.beta.1", "v1.0.0-x-y-z.---"}) {
            final ReleaseVersion result = releaseVersion(setVersion, tag);
            assertEquals("publish.yml rejects the tag " + tag, 0, result.status);
            assertEquals("publish.yml exports another version for " + tag, tag.substring(1), result.exported);
        }
        for (final String tag : new String[] {"1.0.0", "v", "vv1.0", "v1.0", "v1.0.", "v.1.0", "v1x0x0", "xv1.0.0",
                "v1.0.0x", "v1.0.0 ", "v01.0.0", "v1.00.0", "v1.0.00", "v1.0.0+build", "v1.0.0-", "v1.0.0-.rc",
                "v1.0.0-rc.", "v1.0.0-rc..1", "v1.0.0-01", "v1.0.0-rc.01", "v1.0.0-rc_1", "v1.0.0-SNAPSHOT",
                "v1.0.0-snapshot"}) {
            final ReleaseVersion result = releaseVersion(setVersion, tag);
            assertTrue("publish.yml accepts the tag \"" + tag + "\"", result.status != 0);
            assertNull("publish.yml exports a version for the tag \"" + tag + "\"", result.exported);
        }
        final String publish = steps.get(publication).get("run").toString();
        assertTrue("publish.yml publishes another version than the gates build: " + publish,
                publish.contains("-PVERSION_NAME=\"$VERSION_NAME\"")
                        && !java.util.regex.Pattern.compile("(^|[^-\\w])(export\\s+)?VERSION_NAME=", java.util.regex.Pattern.MULTILINE)
                                .matcher(publish.replace("-PVERSION_NAME=", "")).find());
    }

    private static final class ReleaseVersion {
        final int status;
        @Nullable
        final String exported;

        ReleaseVersion(int status, String exported) {
            this.status = status;
            this.exported = exported;
        }
    }

    // Runs the release version step for a tag: its exit status and the VERSION_NAME it exports.
    private static ReleaseVersion releaseVersion(String script, String tag) {
        try {
            final File env = File.createTempFile("github-env", null);
            final File out = File.createTempFile("release-version", null);
            try {
                final ProcessBuilder builder = new ProcessBuilder("bash", "-eo", "pipefail", "-c", script)
                        .redirectErrorStream(true).redirectOutput(out);
                builder.environment().put("GITHUB_REF_NAME", tag);
                builder.environment().put("GITHUB_ENV", env.getAbsolutePath());
                final int status = builder.start().waitFor();
                String version = null;
                for (final String line : Files.readAllLines(env.toPath(), StandardCharsets.UTF_8)) {
                    if (line.startsWith("VERSION_NAME=")) version = line.substring("VERSION_NAME=".length());
                }
                return new ReleaseVersion(status, version);
            } finally {
                assertTrue(env.delete() && out.delete());
            }
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    // Runs a copy of the gates script with stub gradlew and python3 that log their arguments and
    // fail on the command failOn; returns the exit status and the logged commands.
    private static Object[] runGates(File work, int failOn, String version) throws Exception {
        final File root = new File(work, failOn + (version == null ? "" : "-" + version));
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
        builder.environment().remove("VERSION_NAME");
        if (version != null) builder.environment().put("VERSION_NAME", version);
        builder.environment().put("FAIL_ON", failOn < 0 ? "" : expected(version).get(failOn));
        final int status = builder.start().waitFor();
        final List<String> calls = log.exists() ? Files.readAllLines(log.toPath(), StandardCharsets.UTF_8)
                : Arrays.<String>asList();
        return new Object[] {status, calls};
    }

    // Each gate's command as the script runs it, given VERSION_NAME or not: every Gradle gate
    // builds that version.
    private static List<String> expected(String version) {
        final List<String> commands = new java.util.ArrayList<>();
        for (final String command : COMMANDS) {
            commands.add(version == null || !command.startsWith(":") ? command : "-PVERSION_NAME=" + version + " " + command);
        }
        return commands;
    }

    // The script runs every gate's exact command in order when they pass, with the release
    // version when one is given, and fails at the first gate that fails, running none after it.
    @Test
    public void theGatesScriptRunsEveryGateAndStopsAtTheFirstFailure() throws Exception {
        assertTrue(GATES_SCRIPT + " is not executable", new File(root(), GATES_SCRIPT).canExecute());
        final File work = Files.createTempDirectory("artifact-gates").toFile();
        try {
            for (final String version : new String[] {null, "1.2.3"}) {
                final List<String> commands = expected(version);
                for (int failOn = -1; failOn < commands.size(); failOn++) {
                    final Object[] run = runGates(work, failOn, version);
                    final String when = (version == null ? "" : " for " + version)
                            + (failOn < 0 ? "" : " when " + commands.get(failOn) + " failed");
                    assertEquals(GATES_SCRIPT + " ran other commands" + when,
                            commands.subList(0, failOn < 0 ? commands.size() : failOn + 1), run[1]);
                    assertTrue(GATES_SCRIPT + (failOn < 0 ? " failed with stubs that pass" : " succeeded") + when,
                            failOn < 0 == ((Integer) run[0] == 0));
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
