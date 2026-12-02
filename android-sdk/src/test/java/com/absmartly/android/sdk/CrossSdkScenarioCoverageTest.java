package com.absmartly.android.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Guards CrossSdkScenariosTest against losing scenarios silently. The expected inventory is read
 * from the vendored fixture files themselves, so a fixture left out of CrossSdkScenariosTest's
 * resources, or a capability marked unsupported, fails here instead of passing with fewer scenarios.
 */
public class CrossSdkScenarioCoverageTest {
    // The vendored fixtures, found through the test resources rather than the working directory.
    private static File fixtures() throws URISyntaxException {
        final URL directory = CrossSdkScenarioCoverageTest.class.getClassLoader().getResource("cross-sdk");
        assertNotNull("cross-sdk test resources", directory);
        return new File(directory.toURI());
    }

    @Test
    public void everyVendoredScenarioIsReplayed() throws IOException, URISyntaxException {
        final TreeSet<Integer> vendored = new TreeSet<>();
        final File[] files = fixtures().listFiles((dir, file) -> file.endsWith(".json"));
        assertTrue("no vendored fixtures", files != null && files.length > 0);
        for (final File file : files) {
            for (final JsonNode scenario : new ObjectMapper().readTree(file).get("scenarios")) {
                vendored.add(id(scenario.get("name").asText()));
            }
        }
        assertEquals(new ArrayList<>(vendored), new ArrayList<>(ids(false)));
    }

    // The scenario ranges this SDK replays, so a range that goes missing from both the fixtures and the
    // replay list still fails.
    @Test
    public void theReplayedScenarioRangesAreTheExpectedOnes() throws IOException {
        final List<Integer> expected = new ArrayList<>();
        addRange(expected, 203, 227);
        addRange(expected, 230, 253);
        addRange(expected, 300, 332);
        addRange(expected, 400, 425);
        assertEquals(expected, new ArrayList<>(ids(false)));
    }

    // The only scenarios skipped are the ones whose client ABSmartlyAndroid rejects (see UNSUPPORTED).
    @Test
    public void onlyTheUnsupportedClientScenariosAreSkipped() throws IOException {
        final List<Integer> expected = new ArrayList<>();
        expected.add(253);
        expected.add(302);
        expected.add(323);
        assertEquals(expected, new ArrayList<>(ids(true)));
    }

    private static TreeSet<Integer> ids(boolean skippedOnly) throws IOException {
        final TreeSet<Integer> ids = new TreeSet<>();
        for (final Object[] parameters : CrossSdkScenariosTest.scenarios()) {
            final JsonNode scenario = (JsonNode) parameters[1];
            if (!skippedOnly || CrossSdkScenariosTest.unsupportedReason(scenario) != null) {
                ids.add(id((String) parameters[0]));
            }
        }
        return ids;
    }

    private static int id(String name) {
        return Integer.parseInt(name.split(" ", 2)[0]);
    }

    private static void addRange(List<Integer> ids, int first, int last) {
        for (int id = first; id <= last; ++id) {
            ids.add(id);
        }
    }
}
