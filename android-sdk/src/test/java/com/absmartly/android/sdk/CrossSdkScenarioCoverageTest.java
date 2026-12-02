package com.absmartly.android.sdk;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;

/**
 * Guards CrossSdkScenariosTest against losing scenarios silently: a fixture left out of its
 * resources, or a capability marked unsupported, would otherwise still pass with fewer scenarios.
 */
public class CrossSdkScenarioCoverageTest {

    @Test
    public void everyVendoredScenarioIsReplayed() throws IOException {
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
                ids.add(Integer.parseInt(((String) parameters[0]).split(" ", 2)[0]));
            }
        }
        return ids;
    }

    private static void addRange(List<Integer> ids, int first, int last) {
        for (int id = first; id <= last; ++id) {
            ids.add(id);
        }
    }
}
