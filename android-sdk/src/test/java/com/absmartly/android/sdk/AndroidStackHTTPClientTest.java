package com.absmartly.android.sdk;

import com.absmartly.sdk.DefaultHTTPClientConfig;
import com.absmartly.sdk.HTTPClient;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * AndroidHTTPClient on Android's own HttpURLConnection (com.android.okhttp from the Android
 * framework Robolectric loads). Robolectric's default HttpURLConnection is the JDK's, which
 * AndroidHTTPClientTest covers; this checks the request and response handling that differs
 * between the two stacks, such as the gzip Android asks for by default. API 24's framework okhttp
 * calls a System.arraycopy overload that exists only on ART, so it cannot run on the JVM; these
 * tests run on API 34, 35 and 36.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 35, 36})
public class AndroidStackHTTPClientTest {
    private AndroidHTTPClientTest.Server server;
    private AndroidHTTPClient client;

    @Before
    public void setUp() throws Exception {
        server = new AndroidHTTPClientTest.Server();
        final URLStreamHandler handler = (URLStreamHandler) Class.forName("com.android.okhttp.HttpHandler")
                .getDeclaredConstructor().newInstance();
        client = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setRetryInterval(20), handler);
    }

    @After
    public void tearDown() throws IOException {
        client.close();
        server.close();
    }

    private static HTTPClient.Response await(java.util.concurrent.CompletableFuture<HTTPClient.Response> future)
            throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    @Test
    public void getAsksForIdentityAndSendsTheSdkHeaders() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", "application/json; charset=utf-8", "{}"));
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-API-Key", "key");
        headers.put("X-Agent", ABSmartlyAndroid.AGENT);
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("application", "web site");
        final HTTPClient.Response response = await(client.get(server.url("/v1/context"), query, headers));

        final AndroidHTTPClientTest.Received request = server.next();
        assertEquals("GET", request.method);
        assertEquals("/v1/context?application=web%20site", request.target);
        assertEquals("identity", request.header("Accept-Encoding"));
        assertEquals("key", request.header("X-API-Key"));
        assertEquals(ABSmartlyAndroid.AGENT, request.header("X-Agent"));
        assertNull(request.header("Cache-Control"));
        assertEquals(200, response.getStatusCode());
        assertEquals("OK", response.getStatusMessage());
        assertEquals("application/json", response.getContentType());
        assertArrayEquals("{}".getBytes(StandardCharsets.UTF_8), response.getContent());
    }

    @Test
    public void putSendsAFixedLengthJsonBody() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", null, ""));
        final byte[] body = "{\"hashed\":true}".getBytes(StandardCharsets.UTF_8);
        await(client.put(server.url("/v1/context"), null, null, body));
        final AndroidHTTPClientTest.Received request = server.next();
        assertEquals("PUT", request.method);
        assertEquals("application/json; charset=UTF-8", request.header("Content-Type"));
        assertEquals(String.valueOf(body.length), request.header("Content-Length"));
        assertNull(request.header("Transfer-Encoding"));
        assertArrayEquals(body, request.body);
    }

    @Test
    public void errorsRetriesAndRedirectsBehaveAsOnTheJdk() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.of(503, "Busy", null, ""));
        server.replies.add(AndroidHTTPClientTest.Reply.raw(
                "HTTP/1.1 307 Temporary Redirect\r\nLocation: /moved\r\nContent-Length: 0\r\n"));
        server.replies.add(AndroidHTTPClientTest.Reply.of(404, "Nope", "text/plain", "missing"));
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        final HTTPClient.Response response = await(client.put(server.url("/x"), null, null, body));
        assertEquals(404, response.getStatusCode());
        assertEquals("Not Found", response.getStatusMessage());
        assertEquals("text/plain", response.getContentType());
        assertArrayEquals("missing".getBytes(StandardCharsets.UTF_8), response.getContent());
        assertEquals("/x", server.next().target);
        assertEquals("/x", server.next().target);
        final AndroidHTTPClientTest.Received redirected = server.next();
        assertEquals("PUT", redirected.method);
        assertEquals("/moved", redirected.target);
        assertArrayEquals(body, redirected.body);
    }

    @Test
    public void noContentHasNoContentTypeOrContent() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.raw("HTTP/1.1 204 No Content\r\nContent-Type: text/plain\r\n"));
        final HTTPClient.Response response = await(client.get(server.url("/x"), null, null));
        assertEquals(204, response.getStatusCode());
        assertNull(response.getContentType());
        assertNull(response.getContent());
    }
}
