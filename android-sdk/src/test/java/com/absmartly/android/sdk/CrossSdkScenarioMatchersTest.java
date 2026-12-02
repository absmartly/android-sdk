package com.absmartly.android.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** The payload matchers CrossSdkScenariosTest uses, pinned to the cross-SDK runner's semantics. */
public class CrossSdkScenarioMatchersTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) throws IOException {
        return MAPPER.readTree(text);
    }

    @Test
    public void numbersCompareByValueAcrossIntegerAndDecimal() throws IOException {
        assertTrue(CrossSdkScenariosTest.matches(json("1.0"), json("1")));
        assertTrue(CrossSdkScenariosTest.matches(json("1"), json("1.0")));
        assertFalse(CrossSdkScenariosTest.matches(json("2"), json("1")));
    }

    @Test
    public void jsonTypesStayDistinct() throws IOException {
        assertFalse(CrossSdkScenariosTest.matches(json("true"), json("1")));
        assertFalse(CrossSdkScenariosTest.matches(json("\"1\""), json("1")));
        assertFalse(CrossSdkScenariosTest.matches(json("1"), json("\"1\"")));
        assertFalse(CrossSdkScenariosTest.matches(json("null"), json("\"\"")));
    }

    @Test
    public void objectsMatchAsASubsetButAMissingKeyNeverMatches() throws IOException {
        assertTrue(CrossSdkScenariosTest.matches(json("{\"a\":1,\"extra\":2}"), json("{\"a\":1}")));
        assertFalse(CrossSdkScenariosTest.matches(json("{}"), json("{\"a\":null}")));
        assertTrue(CrossSdkScenariosTest.matches(json("{\"a\":null}"), json("{\"a\":null}")));
    }

    @Test
    public void arraysMatchPositionallyWithTheSameLength() throws IOException {
        assertTrue(CrossSdkScenariosTest.matches(json("[1,2]"), json("[1,2]")));
        assertFalse(CrossSdkScenariosTest.matches(json("[2,1]"), json("[1,2]")));
        assertFalse(CrossSdkScenariosTest.matches(json("[1,2,3]"), json("[1,2]")));
    }

    @Test
    public void unorderedUnitsPairOneToOne() throws IOException {
        assertTrue(CrossSdkScenariosTest.matchesUnordered(json("[{\"t\":\"b\"},{\"t\":\"a\"}]"),
                json("[{\"t\":\"a\"},{\"t\":\"b\"}]")));
        assertFalse(CrossSdkScenariosTest.matchesUnordered(json("[{\"t\":\"a\"},{\"t\":\"a\"}]"),
                json("[{\"t\":\"a\"},{\"t\":\"b\"}]")));
        // Each actual element is used once: one "a" cannot satisfy two expected "a"s.
        assertFalse(CrossSdkScenariosTest.matchesUnordered(json("[{\"t\":\"a\"},{\"t\":\"b\"}]"),
                json("[{\"t\":\"a\"},{\"t\":\"a\"}]")));
        assertFalse(CrossSdkScenariosTest.matchesUnordered(json("[{\"t\":\"a\"}]"),
                json("[{\"t\":\"a\"},{\"t\":\"b\"}]")));
    }

    @Test
    public void sameShapeAcceptsOtherValues() throws IOException {
        CrossSdkScenariosTest.assertSameShape("shape", json("{\"id\":2,\"units\":[{\"uid\":\"y\"}]}"),
                json("{\"id\":1,\"units\":[{\"uid\":\"x\"}]}"));
    }

    @Test
    public void sameShapeRejectsAnExtraOrMissingKey() throws IOException {
        assertShapeFails(json("{\"id\":1,\"periodIndex\":0}"), json("{\"id\":1}"));
        assertShapeFails(json("{}"), json("{\"id\":1}"));
        assertShapeFails(json("{\"u\":[{\"a\":1,\"b\":2}]}"), json("{\"u\":[{\"a\":1}]}"));
    }

    @Test
    public void sameShapeRejectsAnotherArrayLengthOrType() throws IOException {
        assertShapeFails(json("{\"u\":[1,2]}"), json("{\"u\":[1]}"));
        assertShapeFails(json("{\"u\":{}}"), json("{\"u\":[]}"));
        assertShapeFails(json("{\"u\":[]}"), json("{\"u\":{}}"));
        assertShapeFails(json("{\"u\":[]}"), json("{\"u\":1}"));
    }

    private static void assertShapeFails(JsonNode actual, JsonNode reference) {
        try {
            CrossSdkScenariosTest.assertSameShape("shape", actual, reference);
        } catch (AssertionError expected) {
            return;
        }
        fail("expected a shape mismatch: " + actual + " vs " + reference);
    }
}
