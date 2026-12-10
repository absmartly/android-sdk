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
 * The tag workflow that publishes the AAR runs every artifact gate of the PR workflow, and runs
 * them before it imports the signing key or publishes.
 */
public class ReleaseWorkflowTest {

    private static final String[] GATES = {
            "check_cross_sdk_scenarios.py",
            ":android-sdk:test",
            ":android-sdk:lint",
            ":android-sdk:assembleRelease",
            ":android-sdk:checkConsumerProguardRules",
            ":android-sdk:assembleDebugAndroidTest",
    };

    // Gradle runs unit tests from the module directory.
    private static List<String> lines(String workflow) throws IOException {
        return Files.readAllLines(new File("../.github/workflows/" + workflow).toPath(), StandardCharsets.UTF_8);
    }

    private static int firstLine(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    public void thePrWorkflowRunsTheGates() throws IOException {
        final List<String> ci = lines("android-ci.yml");
        for (final String gate : GATES) {
            assertTrue("android-ci.yml does not run " + gate, firstLine(ci, gate) >= 0);
        }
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
            if (line < 0 || line > signingKey || line > publication) {
                missing.add(gate);
            }
        }
        assertTrue("publish.yml does not run these before the credentials: " + missing, missing.isEmpty());
    }
}
