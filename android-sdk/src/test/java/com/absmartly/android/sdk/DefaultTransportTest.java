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
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * ABSmartlyAndroid with its default transport against a local collector, under Robolectric: the
 * context is fetched and the exposure published through AndroidHTTPClient, with core-api's
 * requests. Robolectric's HttpURLConnection is the JDK's; AndroidStackHTTPClientTest runs the
 * client on Android's own.
 */
@RunWith(RobolectricTestRunner.class)
public class DefaultTransportTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CONTEXT = "{\"experiments\":[{\"id\":1,\"name\":\"exp_test\",\"iteration\":1,"
            + "\"unitType\":\"session_id\",\"seedHi\":3603515,\"seedLo\":233373850,\"split\":[0.5,0.5],"
            + "\"trafficSeedHi\":449867249,\"trafficSeedLo\":455443629,\"trafficSplit\":[0,1],\"fullOnVariant\":0,"
            + "\"applications\":[{\"name\":\"website\"}],\"variants\":[{\"name\":\"A\",\"config\":null},"
            + "{\"name\":\"B\",\"config\":null}],\"audienceStrict\":false,\"audience\":null}]}";

    private AndroidHTTPClientTest.Server collector;
    private ABSmartlyAndroid sdk;

    @Before
    public void setUp() throws IOException {
        collector = new AndroidHTTPClientTest.Server();
        sdk = ABSmartlyAndroid.builder()
                .endpoint(collector.url("/v1"))
                .apiKey("test-key")
                .application("website")
                .environment("production")
                .applicationVersion("42")
                .context(RuntimeEnvironment.getApplication())
                .build();
    }

    @After
    public void tearDown() throws IOException {
        sdk.close();
        collector.close();
    }

    @Test
    public void fetchesAndPublishesThroughTheDefaultTransport() throws Exception {
        collector.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", "application/json", CONTEXT));
        final com.absmartly.sdk.Context context = sdk.createContext(ContextConfig.create()
                .setUnit("session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec")
                .setPublishDelay(-1));
        context.waitUntilReady();
        assertTrue(context.isReady());
        assertFalse(context.isFailed());

        final AndroidHTTPClientTest.Received get = collector.next();
        assertEquals("GET", get.method);
        assertEquals("/v1/context?application=website&environment=production", get.target);
        assertEquals("test-key", get.header("X-API-Key"));
        assertEquals("website", get.header("X-Application"));
        assertEquals("production", get.header("X-Environment"));
        assertEquals("42", get.header("X-Application-Version"));
        assertEquals(ABSmartlyAndroid.AGENT, get.header("X-Agent"));
        assertNull(get.header("Content-Type"));

        final int variant = context.getTreatment("exp_test");
        collector.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", null, ""));
        context.publish();

        final AndroidHTTPClientTest.Received put = collector.next();
        assertEquals("PUT", put.method);
        assertEquals("/v1/context", put.target);
        assertEquals("application/json; charset=UTF-8", put.header("Content-Type"));
        assertEquals(String.valueOf(put.body.length), put.header("Content-Length"));
        assertEquals("test-key", put.header("X-API-Key"));
        assertEquals(ABSmartlyAndroid.AGENT, put.header("X-Agent"));
        final JsonNode body = MAPPER.readTree(new String(put.body, StandardCharsets.UTF_8));
        assertTrue(body.get("hashed").asBoolean());
        assertEquals("exp_test", body.get("exposures").get(0).get("name").asText());
        assertEquals(variant, body.get("exposures").get(0).get("variant").asInt());
        context.close();
    }

    @Test
    public void aCollectorErrorFailsTheContextWithTheStatusPhrase() throws Exception {
        collector.replies.add(AndroidHTTPClientTest.Reply.of(500, "Oops", "text/plain", "down"));
        final com.absmartly.sdk.Context context = sdk.createContext(ContextConfig.create()
                .setUnit("session_id", "abc"));
        context.waitUntilReady();
        assertTrue(context.isFailed());
        assertEquals(1, collector.arrivals.size());
        context.close();
    }
}
