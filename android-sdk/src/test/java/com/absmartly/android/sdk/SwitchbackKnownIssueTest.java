package com.absmartly.android.sdk;

import com.absmartly.sdk.ContextConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The switchback known issue in the CHANGELOG, through ABSmartlyAndroid: the cluster is read once
 * per period, at the first read, a peek included. A cluster attribute changed after a peek and
 * before the first exposing read is published with an exposure that carries the earlier cluster's
 * variant. core-api 1.10.0 and the JavaScript SDK 1.14 behave this way; when the core fixes it,
 * this test fails and the known issue is dropped with the dependency bump.
 */
@RunWith(RobolectricTestRunner.class)
public class SwitchbackKnownIssueTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // From scenario 422: city 'once-a-2' draws variant 2 and 'once-b-18' draws variant 1 in the
    // period that holds every clock reading until 2069.
    private static final String EXPERIMENT = "exp_sb_read_once";

    private RecordingHTTPClient http;
    private ABSmartlyAndroid sdk;

    @Before
    public void setUp() throws IOException {
        http = new RecordingHTTPClient();
        http.setContextData(MAPPER.writeValueAsString(scenario422().get("contextData")));
        sdk = new ABSmartlyAndroid("https://test.absmartly.io/v1", "key", "website", "test", null,
                RuntimeEnvironment.getApplication(), () -> http);
    }

    @After
    public void tearDown() throws IOException {
        sdk.close();
    }

    private static JsonNode scenario422() throws IOException {
        try (InputStream in = SwitchbackKnownIssueTest.class.getClassLoader()
                .getResourceAsStream("cross-sdk/switchback_scenarios.json")) {
            for (final JsonNode scenario : MAPPER.readTree(in).get("scenarios")) {
                if (scenario.get("name").asText().startsWith("422 ")) {
                    return scenario;
                }
            }
        }
        throw new AssertionError("scenario 422 is not vendored");
    }

    private com.absmartly.sdk.Context context() {
        final com.absmartly.sdk.Context context = sdk.createContext(ContextConfig.create()
                .setUnit("store_id", "once-23")
                .setPublishDelay(-1));
        context.waitUntilReady();
        return context;
    }

    @Test
    public void exposureAfterAPeekKeepsTheClusterReadByThePeek() throws IOException {
        final com.absmartly.sdk.Context fresh = context();
        fresh.setAttribute("city", "once-b-18");
        assertEquals(1, fresh.peekTreatment(EXPERIMENT));
        fresh.close();

        final com.absmartly.sdk.Context context = context();
        context.setAttribute("city", "once-a-2");
        assertEquals(2, context.peekTreatment(EXPERIMENT));
        assertEquals(0, context.getPendingCount());
        context.setAttribute("city", "once-b-18");
        assertEquals(2, context.getTreatment(EXPERIMENT));
        context.publish();

        final List<RecordingHTTPClient.Request> requests = http.requests("PUT");
        final JsonNode body = MAPPER.readTree(requests.get(requests.size() - 1).bodyString());
        assertEquals(1, body.get("exposures").size());
        assertEquals(2, body.get("exposures").get(0).get("variant").asInt());
        final JsonNode attributes = body.get("attributes");
        assertTrue(attributes.toString(), attributes.size() >= 2);
        assertEquals("once-b-18", attributes.get(attributes.size() - 1).get("value").asText());
        context.close();
    }
}
