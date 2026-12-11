package com.absmartly.android.sdk;

import com.absmartly.sdk.DefaultHTTPClientConfig;
import com.absmartly.sdk.HTTPClient;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * AndroidHTTPClient against a local HTTP/1.1 server, checked against what core-api's
 * DefaultHTTPClient (Apache HttpClient 5.1.3) sends and returns for the same calls.
 */
public class AndroidHTTPClientTest {

    /** One request the server received. */
    static final class Received {
        String method;
        String target;
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** A canned response, written as raw HTTP/1.1. */
    static final class Reply {
        final String head;
        final byte[] body;
        final long delayMs;
        final boolean drop;

        Reply(String head, byte[] body, long delayMs, boolean drop) {
            this.head = head;
            this.body = body;
            this.delayMs = delayMs;
            this.drop = drop;
        }

        static Reply of(int code, String reason, String contentType, String body) {
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            final StringBuilder head = new StringBuilder("HTTP/1.1 " + code + " " + reason + "\r\n");
            if (contentType != null) {
                head.append("Content-Type: ").append(contentType).append("\r\n");
            }
            head.append("Content-Length: ").append(bytes.length).append("\r\n");
            return new Reply(head.toString(), bytes, 0, false);
        }

        static Reply raw(String head) {
            return new Reply(head, new byte[0], 0, false);
        }

        static Reply drop() {
            return new Reply(null, new byte[0], 0, true);
        }

        Reply delayed(long ms) {
            return new Reply(head, body, ms, drop);
        }
    }

    /** A single-threaded-per-connection HTTP/1.1 server that closes after each response. */
    static final class Server implements AutoCloseable {
        final ServerSocket socket;
        final BlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
        final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
        final List<Long> arrivals = Collections.synchronizedList(new ArrayList<Long>());
        final Thread thread;

        Server() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!socket.isClosed()) {
                        try {
                            final Socket client = socket.accept();
                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    serve(client);
                                }
                            }).start();
                        } catch (IOException e) {
                            return;
                        }
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + socket.getLocalPort() + path;
        }

        void serve(Socket client) {
            try {
                final InputStream in = client.getInputStream();
                final Received request = new Received();
                final String requestLine = readLine(in);
                if (requestLine == null) {
                    client.close();
                    return;
                }
                arrivals.add(System.nanoTime());
                final String[] parts = requestLine.split(" ");
                request.method = parts[0];
                request.target = parts[1];
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    final int colon = line.indexOf(':');
                    request.headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
                final String length = request.header("Content-Length");
                if (length != null) {
                    final byte[] body = new byte[Integer.parseInt(length)];
                    int read = 0;
                    while (read < body.length) {
                        final int n = in.read(body, read, body.length - read);
                        if (n < 0) {
                            break;
                        }
                        read += n;
                    }
                    request.body = body;
                }
                received.add(request);
                final Reply reply = replies.poll(5, TimeUnit.SECONDS);
                if (reply == null || reply.drop) {
                    client.close();
                    return;
                }
                if (reply.delayMs > 0) {
                    Thread.sleep(reply.delayMs);
                }
                final OutputStream out = client.getOutputStream();
                out.write((reply.head + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(reply.body);
                out.flush();
                client.close();
            } catch (IOException | InterruptedException e) {
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
        }

        static String readLine(InputStream in) throws IOException {
            final ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    final byte[] bytes = line.toByteArray();
                    final int end = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                    return new String(bytes, 0, end, StandardCharsets.ISO_8859_1);
                }
                line.write(b);
            }
            return line.size() > 0 ? line.toString("ISO-8859-1") : null;
        }

        Received next() throws InterruptedException {
            final Received request = received.poll(10, TimeUnit.SECONDS);
            assertTrue("the server received no request", request != null);
            return request;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private Server server;
    private AndroidHTTPClient client;

    @Before
    public void setUp() throws IOException {
        server = new Server();
    }

    @After
    public void tearDown() throws IOException {
        if (client != null) {
            client.close();
        }
        server.close();
    }

    private AndroidHTTPClient client(DefaultHTTPClientConfig config) {
        client = AndroidHTTPClient.create(config);
        return client;
    }

    private static Map<String, String> sdkHeaders() {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-API-Key", "key");
        headers.put("X-Application", "website");
        headers.put("X-Environment", "production");
        headers.put("X-Application-Version", "0");
        headers.put("X-Agent", ABSmartlyAndroid.AGENT);
        return headers;
    }

    private static Map<String, String> contextQuery() {
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("application", "website");
        query.put("environment", "production");
        return query;
    }

    private static HTTPClient.Response await(CompletableFuture<HTTPClient.Response> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    private static Throwable failure(CompletableFuture<HTTPClient.Response> future) throws Exception {
        try {
            future.get(20, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (CancellationException e) {
            return e;
        }
        fail("expected the request to fail");
        return null;
    }

    @Test
    public void getSendsTheSdkHeadersAndQueryWithoutABody() throws Exception {
        server.replies.add(Reply.of(200, "OK", "application/json; charset=utf-8", "{\"experiments\":[]}"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .get(server.url("/v1/context"), contextQuery(), sdkHeaders()));

        final Received request = server.next();
        assertEquals("GET", request.method);
        assertEquals("/v1/context?application=website&environment=production", request.target);
        assertEquals("key", request.header("X-API-Key"));
        assertEquals("website", request.header("X-Application"));
        assertEquals("production", request.header("X-Environment"));
        assertEquals("0", request.header("X-Application-Version"));
        assertEquals(ABSmartlyAndroid.AGENT, request.header("X-Agent"));
        assertEquals("identity", request.header("Accept-Encoding"));
        assertNull(request.header("Content-Type"));
        assertNull(request.header("Content-Length"));
        assertNull(request.header("Cookie"));
        assertNull(request.header("Cache-Control"));
        assertNull(request.header("Pragma"));

        assertEquals(200, response.getStatusCode());
        assertEquals("OK", response.getStatusMessage());
        assertEquals("application/json", response.getContentType());
        assertArrayEquals("{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8), response.getContent());
    }

    @Test
    public void putSendsTheBodyAsJsonWithItsLength() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        final byte[] body = "{\"hashed\":true,\"units\":[]}".getBytes(StandardCharsets.UTF_8);
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .put(server.url("/v1/context"), null, sdkHeaders(), body));

        final Received request = server.next();
        assertEquals("PUT", request.method);
        assertEquals("/v1/context", request.target);
        assertEquals("application/json; charset=UTF-8", request.header("Content-Type"));
        assertEquals(String.valueOf(body.length), request.header("Content-Length"));
        assertArrayEquals(body, request.body);
        assertEquals(ABSmartlyAndroid.AGENT, request.header("X-Agent"));
        assertEquals(200, response.getStatusCode());
        assertNull(response.getContentType());
        assertArrayEquals(new byte[0], response.getContent());
    }

    @Test
    public void postSendsTheBodyAsJson() throws Exception {
        server.replies.add(Reply.of(201, "Created", "application/json", "{}"));
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .post(server.url("/v1/context"), null, null, body));

        final Received request = server.next();
        assertEquals("POST", request.method);
        assertEquals("application/json; charset=UTF-8", request.header("Content-Type"));
        assertArrayEquals(body, request.body);
        assertEquals(201, response.getStatusCode());
    }

    @Test
    public void aCallerContentTypeIsKept() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/x-custom");
        await(client(DefaultHTTPClientConfig.create()).put(server.url("/x"), null, headers, new byte[]{1}));
        assertEquals("application/x-custom", server.next().header("Content-Type"));
    }

    @Test
    public void queryValuesArePercentEncodedAndAppendedToAnExistingQuery() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("my app", "my app/é");
        query.put("flag", null);
        await(client(DefaultHTTPClientConfig.create()).get(server.url("/v1/context?x=1"), query, null));
        assertEquals("/v1/context?x=1&my%20app=my%20app%2F%C3%A9&flag", server.next().target);
        // An existing query is re-encoded as Apache parses it: '+' is a plus sign, not a blank.
        assertEquals("http://h:1/p?a=b%2Bc&q=1", AndroidHTTPClient.requestUri("http://h:1/p?a=b+c",
                java.util.Collections.singletonMap("q", "1")).toString());
    }

    @Test
    public void anEmptyPathIsSentAsSlash() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        await(client(DefaultHTTPClientConfig.create()).get(server.url(""), null, null));
        assertEquals("/", server.next().target);
        // The platform also requests "/" for a URL without a path, so check the URI as well, with
        // a query, where Apache sends "/?a=1".
        assertEquals("http://h:1/?a=1", AndroidHTTPClient.requestUri("http://h:1?a=1", null).toString());
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("b", "2");
        assertEquals("http://h:1/?b=2", AndroidHTTPClient.requestUri("http://h:1", query).toString());
    }

    @Test
    public void aPutWithoutABodySendsTheQueryAsAForm() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("a b", "c&d");
        await(client(DefaultHTTPClientConfig.create()).put(server.url("/x"), query, null, null));
        final Received request = server.next();
        assertEquals("/x", request.target);
        assertEquals("application/x-www-form-urlencoded; charset=ISO-8859-1", request.header("Content-Type"));
        assertEquals("a+b=c%26d", new String(request.body, StandardCharsets.US_ASCII));
    }

    @Test
    public void errorStatusesAreReturnedNotThrown() throws Exception {
        server.replies.add(Reply.of(404, "Not Found", "text/plain", "missing"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .get(server.url("/v1/context"), null, null));
        assertEquals(404, response.getStatusCode());
        assertEquals("Not Found", response.getStatusMessage());
        assertEquals("text/plain", response.getContentType());
        assertArrayEquals("missing".getBytes(StandardCharsets.UTF_8), response.getContent());
        assertEquals(1, server.arrivals.size());
    }

    @Test
    public void a500IsNotRetried() throws Exception {
        server.replies.add(Reply.of(500, "Internal Server Error", null, ""));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .get(server.url("/x"), null, null));
        assertEquals(500, response.getStatusCode());
        assertEquals(1, server.arrivals.size());
    }

    // As DefaultHTTPClient, the message is the standard English phrase for the status code, not
    // the one the server sent.
    @Test
    public void theStatusMessageIsTheStandardPhraseForTheCode() throws Exception {
        server.replies.add(Reply.of(500, "Something Else", null, ""));
        server.replies.add(Reply.of(302, "Found", null, ""));
        server.replies.add(Reply.of(299, "Custom", null, ""));
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create());
        assertEquals("Internal Server Error", await(http.get(server.url("/x"), null, null)).getStatusMessage());
        assertEquals("Moved Temporarily", await(http.get(server.url("/x"), null, null)).getStatusMessage());
        assertNull(await(http.get(server.url("/x"), null, null)).getStatusMessage());
    }

    @Test
    public void notModifiedHasNoContentTypeOrContent() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 304 Not Modified\r\nContent-Type: application/json\r\n"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .get(server.url("/x"), null, null));
        assertEquals(304, response.getStatusCode());
        assertNull(response.getContentType());
        assertNull(response.getContent());
    }

    // Apache reads a body that ends before its Content-Length as an I/O failure, and retries.
    @Test
    public void aTruncatedBodyIsAnIoFailure() throws Exception {
        server.replies.add(new Reply("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n",
                "abc".getBytes(StandardCharsets.UTF_8), 0, false));
        server.replies.add(Reply.of(200, "OK", null, "0123456789"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .put(server.url("/x"), null, null, new byte[]{1}));
        assertArrayEquals("0123456789".getBytes(StandardCharsets.UTF_8), response.getContent());
        assertEquals(2, server.arrivals.size());
    }

    @Test
    public void noContentHasNoContentTypeOrContent() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 204 No Content\r\nContent-Type: application/json\r\n"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .get(server.url("/x"), null, null));
        assertEquals(204, response.getStatusCode());
        assertNull(response.getContentType());
        assertNull(response.getContent());
    }

    @Test
    public void a502And503AreRetriedUpToMaxRetriesWithDoublingDelays() throws Exception {
        // maxRetries 3, retryInterval 85 ms: retryIntervalUs = 2000 * 80 / 8 = 20000, so the waits
        // are 5 + 20, 5 + 40 and 5 + 80 ms, as DefaultHTTPClientRetryStrategy computes them.
        server.replies.add(Reply.of(502, "Bad Gateway", null, ""));
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.of(200, "OK", null, "done"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create()
                .setMaxRetries(3).setRetryInterval(85)).get(server.url("/x"), null, null));
        assertEquals(200, response.getStatusCode());
        assertEquals(4, server.arrivals.size());
        final long[] expected = {25, 45, 85};
        for (int i = 0; i < expected.length; ++i) {
            final long gapMs = TimeUnit.NANOSECONDS.toMillis(server.arrivals.get(i + 1) - server.arrivals.get(i));
            assertTrue("retry " + (i + 1) + " waited " + gapMs + " ms, expected at least " + expected[i],
                    gapMs >= expected[i]);
        }
    }

    // The exact waits, from DefaultHTTPClientRetryStrategy's formula with its defaults (333 ms, 5
    // retries) and with the values above.
    @Test
    public void theRetryDelaysAreDefaultHttpClientRetryStrategys() {
        final long defaultUs = AndroidHTTPClient.retryIntervalUs(333, 5);
        assertEquals(20500, defaultUs);
        final long[] defaults = {25, 46, 87, 169, 333};
        for (int i = 0; i < defaults.length; ++i) {
            assertEquals(defaults[i], AndroidHTTPClient.retryDelayMs(i + 1, defaultUs));
        }
        final long us = AndroidHTTPClient.retryIntervalUs(85, 3);
        assertEquals(20000, us);
        assertEquals(25, AndroidHTTPClient.retryDelayMs(1, us));
        assertEquals(45, AndroidHTTPClient.retryDelayMs(2, us));
        assertEquals(85, AndroidHTTPClient.retryDelayMs(3, us));
        assertEquals(0, AndroidHTTPClient.retryIntervalUs(4, 3));
        assertEquals(5, AndroidHTTPClient.retryDelayMs(3, 0));
    }

    // Apache retries an I/O failure at once, even after a 503 retry waited.
    @Test
    public void anIoFailureIsRetriedWithoutWaiting() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.drop());
        server.replies.add(Reply.of(200, "OK", null, ""));
        assertEquals(200, await(client(DefaultHTTPClientConfig.create().setRetryInterval(1000))
                .put(server.url("/x"), null, null, new byte[]{1})).getStatusCode());
        assertEquals(3, server.arrivals.size());
        final long ioGapMs = TimeUnit.NANOSECONDS.toMillis(server.arrivals.get(2) - server.arrivals.get(1));
        assertTrue("the I/O retry waited " + ioGapMs + " ms", ioGapMs < 50);
    }

    // An I/O retry starts the redirects over too.
    @Test
    public void anIoRetryStartsTheRedirectsOver() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 307 Temporary Redirect\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.drop());
        server.replies.add(Reply.raw("HTTP/1.1 307 Temporary Redirect\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, "done"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .put(server.url("/x"), null, null, new byte[]{1}));
        assertEquals(200, response.getStatusCode());
        assertEquals(4, server.arrivals.size());
    }

    // A retried request starts its redirects over, as Apache runs a retry from the head of its
    // exec chain: following the same redirect again is not a circle.
    @Test
    public void aRetryStartsTheRedirectsOver() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, "done"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create().setRetryInterval(5))
                .get(server.url("/x"), null, null));
        assertEquals(200, response.getStatusCode());
        assertEquals("/x", server.next().target);
        assertEquals("/a", server.next().target);
        assertEquals("/a", server.next().target);
        assertEquals("/a", server.next().target);
    }

    @Test
    public void redirectsStopAfterFifty() throws Exception {
        for (int i = 0; i <= AndroidHTTPClient.MAX_REDIRECTS; ++i) {
            server.replies.add(Reply.raw("HTTP/1.1 307 Temporary Redirect\r\nLocation: /r" + i
                    + "\r\nContent-Length: 0\r\n"));
        }
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.net.ProtocolException);
        assertEquals("Maximum redirects (50) exceeded", failure.getMessage());
        assertEquals(AndroidHTTPClient.MAX_REDIRECTS + 1, server.arrivals.size());
    }

    @Test
    public void fiftyRedirectsAreFollowed() throws Exception {
        for (int i = 0; i < AndroidHTTPClient.MAX_REDIRECTS; ++i) {
            server.replies.add(Reply.raw("HTTP/1.1 307 Temporary Redirect\r\nLocation: /r" + i
                    + "\r\nContent-Length: 0\r\n"));
        }
        server.replies.add(Reply.of(200, "OK", null, ""));
        assertEquals(200, await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null))
                .getStatusCode());
    }

    @Test
    public void aRedirectLocationIsNormalizedWithALowerCaseHost() throws Exception {
        assertEquals("http://h:1/x/z", AndroidHTTPClient.locationUri(URI.create("http://h:1/a/b"), "/x/./y/../z")
                .toString());
        assertEquals("http://example.com:8/p", AndroidHTTPClient.locationUri(URI.create("http://h:1/a"),
                "http://EXAMPLE.com:8/p").toString());
        assertEquals("http://h:1/a/c", AndroidHTTPClient.locationUri(URI.create("http://h:1/a/b"), "c").toString());
        assertEquals("http://example.com/x/z", AndroidHTTPClient.locationUri(URI.create("http://h:1/a"),
                "http://example.com/x/./y/../z").toString());
    }

    // Lower-casing the host keeps the Location's percent-encoding, as Apache does.
    @Test
    public void anAbsoluteRedirectKeepsItsPercentEncoding() throws Exception {
        assertEquals("http://example.com:8/p%2Fq?x=a%26b&y=%3D#f%20g", AndroidHTTPClient.locationUri(
                URI.create("http://h:1/a"), "http://EXAMPLE.com:8/p%2Fq?x=a%26b&y=%3D#f%20g").toString());
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://LOCALHOST:" + server.socket.getLocalPort()
                + "/p%2Fq?x=a%26b\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null));
        server.next();
        assertEquals("/p%2Fq?x=a%26b", server.next().target);
    }

    // Each Location resolves to the URI Apache's DefaultRedirectStrategy.getLocationURI gives for a
    // request to http://req.example:81/a/b?q=1 (measured with httpclient5 5.1.3).
    @Test
    public void redirectLocationsResolveAsInApache() throws Exception {
        final String[][] cases = {
                {"//OTHER.host/p%2F", "http://other.host/p%2F"},
                {"//OTHER.host", "http://other.host/"},
                {"//u@OTHER.host:9/x?y#z", "http://u@other.host:9/x?y#z"},
                {"http://us%40er:p@HOST/x", "http://us%40er:p@host/x"},
                {"http://HOST", "http://host/"},
                {"http://HOST/x?#f", "http://host/x?#f"},
                {"http://HOST/../x", "http://host/../x"},
                {"http://api_server/x", "http://api_server/x"},
                {"?only=query", "http://req.example:81/?only=query"},
                {"#frag", "http://req.example:81/#frag"},
                {"", "http://req.example:81/"},
                {"x?", "http://req.example:81/a/x"},
                {"x?=v", "http://req.example:81/a/x"},
                {"x?a=1&&b=2", "http://req.example:81/a/x?a=1&b=2"},
                {"x?a=%41&b=c+d", "http://req.example:81/a/x?a=A&b=c%2Bd"},
                {"%7Euser/a%20b", "http://req.example:81/a/~user/a%20b"},
                {"/a:b", "http://req.example:81/a%3Ab"},
                {"/p/a%2Fb", "http://req.example:81/p/a%2Fb"},
                {"../../../x", "http://req.example:81/x"},
                {"/a//b/", "http://req.example:81/a/b/"},
                {"/a/%2e%2e/b", "http://req.example:81/b"},
                {"/%C3%A9/x", "http://req.example:81/%C3%A9/x"},
                {"/%2e", "http://req.example:81/"},
                {"/..", "http://req.example:81/"},
                {"/%E4%B8%AD?%E4%B8%AD=%C3%A9", "http://req.example:81/%E4%B8%AD?%E4%B8%AD=%C3%A9"},
                {"http://U@API_SERVER:8/x", "http://U@api_server:8/x"},
                {"//API_SERVER/../x", "http://api_server/x"},
                {"http://x@y@HOST_A/y", "http://x@y%40host_a/y"},
                {"http://%6Cocalhost:8/y", "http://localhost:8/y"},
                {"http://API%5FSERVER/y", "http://api_server/y"},
                {"http://api_server:/y", "http://api_server/y"},
                {"http://a:b:c/y", "http://a:b:c/y"},
                {"http://A_B:+1/y", "http://a_b:1/y"},
                {"http://127.0.0.1%3A8/y", "http://127.0.0.1%3A8/y"},
                {"http://A%C3%A9_B/y", "http://a%C3%A9_b/y"},
                {"http://%E4%B8%AD_c/y", "http://%E4%B8%AD_c/y"},
                {"http://A%20B/y", "http://a%20b/y"},
        };
        for (final String[] c : cases) {
            assertEquals(c[0], c[1], AndroidHTTPClient.locationUri(URI.create("http://req.example:81/a/b?q=1"), c[0])
                    .toString());
        }
        // From a request to a host the URI parser rejects.
        assertEquals("http://api_server:81/a/x", AndroidHTTPClient.locationUri(URI.create("http://API_SERVER:81/a/b"), "x")
                .toString());
    }

    // A protocol-relative Location keeps the request's scheme, and an empty-path one goes to "/".
    @Test
    public void protocolRelativeAndEmptyPathRedirectsAreFollowed() throws Exception {
        final int port = server.socket.getLocalPort();
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: //LOCALHOST:" + port + "/p%2Fq\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: #frag\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        assertEquals(200, await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null))
                .getStatusCode());
        assertEquals("/x", server.next().target);
        assertEquals("/p%2Fq", server.next().target);
        assertEquals("/", server.next().target);
    }

    // As Apache's route planner: a URL without a host or with another scheme fails once.
    @Test
    public void aUrlApacheCannotRouteFailsWithoutRetrying() throws Exception {
        final String[][] cases = {
                {"http:///x", "Target host is not specified"},
                {"http://a:b:c/y", "Target host is not specified"},
                {"http://host:1:/y", "Target host is not specified"},
                {"http://a_b:12x/y", "Target host is not specified"},
                {"//127.0.0.1/x", "Protocol scheme is not specified"},
                {"//:1/x", "Protocol scheme is not specified"},
                {"FTP://127.0.0.1/x", "Unroutable protocol scheme: ftp://127.0.0.1"},
                {"ftp://x@y@a_b/x", "Unroutable protocol scheme: ftp://y@a_b"},
                {"ftp://127.0.0.1:21/x", "Unroutable protocol scheme: ftp://127.0.0.1"},
        };
        client(DefaultHTTPClientConfig.create().setMaxRetries(3));
        for (final String[] c : cases) {
            final Throwable failure = failure(client.get(c[0], null, null));
            assertTrue(c[0] + ": " + failure, failure instanceof java.net.ProtocolException);
            assertEquals(c[0], c[1], failure.getMessage());
        }
    }

    // Requests reuse a kept-alive connection, as Apache's pool does.
    @Test
    public void requestsReuseAKeptAliveConnection() throws Exception {
        assertEquals(1, connectionsForThreeGets(client(DefaultHTTPClientConfig.create())));
    }

    // Serves "ok" keep-alive and returns how many connections three GETs took.
    static int connectionsForThreeGets(HTTPClient http) throws Exception {
        final ServerSocket keepAlive = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final AtomicInteger accepted = new AtomicInteger();
        final List<Socket> sockets = new ArrayList<>();
        final boolean[] stopping = new boolean[1];
        final Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!keepAlive.isClosed()) {
                    try (Socket socket = keepAlive.accept()) {
                        synchronized (sockets) {
                            if (stopping[0]) {
                                return;
                            }
                            sockets.add(socket);
                        }
                        accepted.incrementAndGet();
                        final InputStream in = socket.getInputStream();
                        String line;
                        while ((line = Server.readLine(in)) != null) {
                            while ((line = Server.readLine(in)) != null && !line.isEmpty()) {
                            }
                            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                                    .getBytes(StandardCharsets.ISO_8859_1));
                            socket.getOutputStream().flush();
                        }
                    } catch (IOException e) {
                        return;
                    }
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        try {
            for (int i = 0; i < 3; i++) {
                assertEquals(200, await(http.get("http://127.0.0.1:" + keepAlive.getLocalPort() + "/x", null, null))
                        .getStatusCode());
            }
            return accepted.get();
        } finally {
            synchronized (sockets) {
                stopping[0] = true;
                for (final Socket socket : sockets) {
                    socket.close();
                }
            }
            keepAlive.close();
            acceptor.join(5000);
        }
    }

    // A host the URI parser does not accept (an underscore) fails the name lookup, as with Apache,
    // rather than inside the client.
    @Test
    public void aHostTheUriParserRejectsFailsTheLookup() throws Exception {
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setMaxRetries(0))
                .get("http://api_server.invalid:" + server.socket.getLocalPort() + "/x", null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.net.UnknownHostException);
        assertTrue(server.arrivals.isEmpty());

        // A redirect to such a host is followed to the lookup too.
        server.arrivals.clear();
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://api_server.invalid:"
                + server.socket.getLocalPort() + "/y\r\nContent-Length: 0\r\n"));
        final Throwable redirected = failure(client.get(server.url("/x"), null, null));
        assertTrue(String.valueOf(redirected), redirected instanceof java.net.UnknownHostException);
    }

    // An empty host fails before any connection, as with Apache: a URL with IllegalArgumentException
    // (Apache's HttpHost), a redirect with a ProtocolException.
    @Test
    public void anEmptyHostFailsBeforeConnecting() throws Exception {
        final int port = server.socket.getLocalPort();
        client(DefaultHTTPClientConfig.create().setMaxRetries(3));
        for (final String url : new String[] {"http://:" + port + "/x", "http://u@:" + port + "/x"}) {
            final Throwable failure = failure(client.get(url, null, null));
            assertTrue(url + ": " + failure, failure instanceof IllegalArgumentException);
            assertEquals("Host name must not be empty", failure.getMessage());
        }
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://:" + port + "/y\r\nContent-Length: 0\r\n"));
        final Throwable redirected = failure(client.get(server.url("/x"), null, null));
        assertTrue(String.valueOf(redirected), redirected instanceof java.net.ProtocolException);
        assertEquals("Redirect URI does not specify a valid host name: http://:" + port + "/y", redirected.getMessage());
        assertEquals(1, server.arrivals.size());

        // An authority Apache finds no host in (a port that is not a number) fails the same way.
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://a:b:c/y\r\nContent-Length: 0\r\n"));
        final Throwable unparsed = failure(client.get(server.url("/x"), null, null));
        assertEquals("Redirect URI does not specify a valid host name: http://a:b:c/y", unparsed.getMessage());
    }

    // Apache takes the host after the first '@' of an authority the URI parser rejects, so a
    // second '@' stays in the host name, which no lookup resolves; the platform must not connect to
    // what follows it.
    @Test
    public void aSecondAtSignStaysInTheHostName() throws Exception {
        final String url = "http://x@y@127.0.0.1:" + server.socket.getLocalPort() + "/y";
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setMaxRetries(1)).get(url, null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.net.UnknownHostException);
        assertEquals("y@127.0.0.1", failure.getMessage());
        assertTrue(server.arrivals.isEmpty());
    }

    // An upper-case host the URI parser rejects shares the route, and so the per-route connection
    // limit, of its lower-case form, as in Apache's pool.
    @Test
    public void anUnparsedHostsRouteIgnoresCase() throws Exception {
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(0));
        assertTrue(failure(http.get("http://a_b.invalid/x", null, null)) instanceof java.net.UnknownHostException);
        assertTrue(failure(http.get("http://A_B.invalid:80/x", null, null)) instanceof java.net.UnknownHostException);
        assertEquals(1, http.routeCount());
    }

    // The look-alike guard applies to the host of an unparsed authority only: a parsed host, a '~'
    // or an encoded '@' in the user info goes to the lookup and gets a route.
    @Test
    public void plainHostsGoToTheLookup() throws Exception {
        final String[] urls = {
                "http://[::1%25lo]:1/x", "http://a~b_c.invalid/x", "http://u%40x@a_b.invalid/x",
        };
        for (int i = 0; i < urls.length; i++) {
            final AndroidHTTPClient http = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0));
            try {
                assertTrue(urls[i], failure(http.get(urls[i], null, null)) instanceof IOException);
                assertEquals(urls[i], 1, http.routeCount());
            } finally {
                http.close();
            }
        }
    }

    // A decoded ':' stays part of the host name, so the redirect does not reach that port.
    @Test
    public void aRedirectToAnEncodedColonDoesNotReachThePort() throws Exception {
        final int port = server.socket.getLocalPort();
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1%3A" + port
                + "/y\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setMaxRetries(0))
                .get(server.url("/x"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.net.UnknownHostException);
        assertEquals(1, server.arrivals.size());
    }

    // A percent-encoded host in a Location is decoded, as Apache's normalization does.
    @Test
    public void aRedirectToAPercentEncodedHostIsFollowed() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: http://%6Cocalhost:" + server.socket.getLocalPort()
                + "/y\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        assertEquals(200, await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null))
                .getStatusCode());
        server.next();
        assertEquals("/y", server.next().target);
    }

    @Test
    public void the503AfterTheLastRetryIsReturned() throws Exception {
        for (int i = 0; i < 3; ++i) {
            server.replies.add(Reply.of(503, "Service Unavailable", null, "busy"));
        }
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create()
                .setMaxRetries(2).setRetryInterval(5)).get(server.url("/x"), null, null));
        assertEquals(503, response.getStatusCode());
        assertEquals("Service Unavailable", response.getStatusMessage());
        assertEquals(3, server.arrivals.size());
    }

    @Test
    public void aPutIsRetriedWithItsBody() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        await(client(DefaultHTTPClientConfig.create().setRetryInterval(5)).put(server.url("/x"), null, null, body));
        assertArrayEquals(body, server.next().body);
        assertArrayEquals(body, server.next().body);
    }

    // Counted with a PUT: the platform never resends a request body on its own (see the class
    // documentation for a GET).
    @Test
    public void ioFailuresAreRetriedThenReported() throws Exception {
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        server.replies.add(Reply.drop());
        server.replies.add(Reply.drop());
        server.replies.add(Reply.of(200, "OK", null, ""));
        assertEquals(200, await(client(DefaultHTTPClientConfig.create().setMaxRetries(2))
                .put(server.url("/x"), null, null, body)).getStatusCode());
        assertEquals(3, server.arrivals.size());

        server.arrivals.clear();
        server.replies.add(Reply.drop());
        server.replies.add(Reply.drop());
        server.replies.add(Reply.drop());
        final Throwable failure = failure(client.put(server.url("/x"), null, null, body));
        assertTrue(String.valueOf(failure), failure instanceof IOException);
        assertEquals(3, server.arrivals.size());
    }

    // Apache fails a response it cannot parse (a ParseException) without retrying it, so a PUT that
    // reached a server is not sent again.
    @Test
    public void aResponseThatIsNotHttpIsNotRetried() throws Exception {
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        client(DefaultHTTPClientConfig.create().setMaxRetries(3));
        for (final String head : new String[] {"NOT HTTP AT ALL\r\n", "HTTP/1.1 abc OK\r\n"}) {
            server.arrivals.clear();
            server.replies.add(Reply.raw(head));
            server.replies.add(Reply.of(200, "OK", null, ""));
            final Throwable failure = failure(client.put(server.url("/x"), null, null, body));
            assertTrue(head + ": " + failure, failure instanceof java.net.ProtocolException);
            assertEquals(head, 1, server.arrivals.size());
            server.replies.clear();
        }
    }

    // Apache never answers from a cache, also when the app installed a ResponseCache.
    @Test
    public void anAppResponseCacheIsNotUsed() throws Exception {
        final AtomicInteger lookups = new AtomicInteger();
        final java.net.ResponseCache previous = java.net.ResponseCache.getDefault();
        java.net.ResponseCache.setDefault(new java.net.ResponseCache() {
            @Override
            public java.net.CacheResponse get(URI uri, String method, Map<String, List<String>> headers) {
                lookups.incrementAndGet();
                return new java.net.CacheResponse() {
                    @Override
                    public Map<String, List<String>> getHeaders() {
                        final Map<String, List<String>> cached = new LinkedHashMap<>();
                        cached.put(null, Collections.singletonList("HTTP/1.1 200 OK"));
                        cached.put("Content-Length", Collections.singletonList("6"));
                        return cached;
                    }

                    @Override
                    public InputStream getBody() {
                        return new java.io.ByteArrayInputStream("cached".getBytes(StandardCharsets.UTF_8));
                    }
                };
            }

            @Override
            public java.net.CacheRequest put(URI uri, java.net.URLConnection connection) {
                lookups.incrementAndGet();
                return null;
            }
        });
        try {
            server.replies.add(Reply.of(200, "OK", "application/json", "{}"));
            final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                    .get(server.url("/v1/context"), contextQuery(), sdkHeaders()));
            assertArrayEquals("{}".getBytes(StandardCharsets.UTF_8), response.getContent());
            assertEquals(1, server.arrivals.size());
            assertEquals(0, lookups.get());
        } finally {
            java.net.ResponseCache.setDefault(previous);
        }
    }

    @Test
    public void aCallerAcceptEncodingIsSentInsteadOfIdentity() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, ""));
        final Map<String, String> headers = sdkHeaders();
        headers.put("Accept-Encoding", "br");
        await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, headers));
        assertEquals("br", server.next().header("Accept-Encoding"));
    }

    @Test
    public void zeroMaxRetriesSendsOnce() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create().setMaxRetries(0))
                .get(server.url("/x"), null, null));
        assertEquals(503, response.getStatusCode());
        assertEquals(1, server.arrivals.size());
    }

    @Test
    public void aConnectionRefusalFailsWithAnIOException() throws Exception {
        final String url = server.url("/x");
        server.close();
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setMaxRetries(1))
                .get(url, null, null));
        assertTrue(String.valueOf(failure), failure instanceof IOException);
    }

    @Test
    public void redirectsAreFollowedKeepingMethodAndBodyFor307() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 307 Temporary Redirect\r\nLocation: /moved\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        await(client(DefaultHTTPClientConfig.create()).put(server.url("/x"), null, sdkHeaders(), body));
        server.next();
        final Received redirected = server.next();
        assertEquals("PUT", redirected.method);
        assertEquals("/moved", redirected.target);
        assertArrayEquals(body, redirected.body);
        assertEquals("key", redirected.header("X-API-Key"));
    }

    @Test
    public void a303TurnsAPutIntoAGetWithoutTheOriginalHeaders() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 303 See Other\r\nLocation: /other\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        await(client(DefaultHTTPClientConfig.create()).put(server.url("/x"), null, sdkHeaders(), new byte[]{1}));
        server.next();
        final Received redirected = server.next();
        assertEquals("GET", redirected.method);
        assertEquals("/other", redirected.target);
        assertNull(redirected.header("X-API-Key"));
        assertNull(redirected.header("Content-Length"));
    }

    @Test
    public void a302TurnsAPostIntoAGetWithoutTheBody() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /found\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        await(client(DefaultHTTPClientConfig.create()).post(server.url("/x"), null, null, new byte[]{1, 2}));
        server.next();
        final Received redirected = server.next();
        assertEquals("GET", redirected.method);
        assertEquals("/found", redirected.target);
        assertEquals(0, redirected.body.length);
    }

    @Test
    public void a302KeepsAPutWithItsBody() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /found\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", null, ""));
        await(client(DefaultHTTPClientConfig.create()).put(server.url("/x"), null, null, new byte[]{1, 2}));
        server.next();
        final Received redirected = server.next();
        assertEquals("PUT", redirected.method);
        assertArrayEquals(new byte[]{1, 2}, redirected.body);
    }

    @Test
    public void aRedirectWithoutLocationIsReturned() throws Exception {
        server.replies.add(Reply.of(302, "Found", null, ""));
        assertEquals(302, await(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null))
                .getStatusCode());
    }

    @Test
    public void aCircularRedirectFails() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /a\r\nContent-Length: 0\r\n"));
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.net.ProtocolException);
        assertTrue(failure.getMessage(), failure.getMessage().startsWith("Circular redirect"));
    }

    @Test
    public void anUnsupportedResponseCharsetFailsTheRequest() throws Exception {
        server.replies.add(Reply.of(200, "OK", "application/json; charset=no-such-charset", "{}"));
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create()).get(server.url("/x"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof java.nio.charset.UnsupportedCharsetException);
    }

    // Apache reads past an informational response to the final one; so does the JDK's connection.
    @Test
    public void anEarlyHintsResponseIsFollowedByTheFinalResponse() throws Exception {
        server.replies.add(Reply.raw("HTTP/1.1 103 Early Hints\r\nLink: </a.css>; rel=preload\r\n\r\n"
                + "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 0\r\n"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create())
                .put(server.url("/x"), null, null, "{}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(200, response.getStatusCode());
        assertEquals("text/plain", response.getContentType());
        assertEquals(1, server.arrivals.size());
    }

    // Apache discards the entity of a response it retries or redirects without parsing its
    // Content-Type, so an unsupported charset there does not stop the follow-up request.
    @Test
    public void anUnsupportedCharsetOnARetriedOrRedirectedResponseIsIgnored() throws Exception {
        server.replies.add(Reply.of(503, "Busy", "text/plain; charset=no-such-charset", "busy"));
        server.replies.add(Reply.raw("HTTP/1.1 302 Found\r\nLocation: /moved\r\n"
                + "Content-Type: text/html; charset=no-such-charset\r\nContent-Length: 0\r\n"));
        server.replies.add(Reply.of(200, "OK", "application/json; charset=utf-8", "{}"));
        final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create().setRetryInterval(20))
                .get(server.url("/x"), null, null));
        assertEquals(200, response.getStatusCode());
        assertEquals("application/json", response.getContentType());
        assertEquals("/x", server.next().target);
        assertEquals("/x", server.next().target);
        assertEquals("/moved", server.next().target);
    }

    @Test
    public void theMimeTypeIsReturnedAsSent() {
        assertEquals("application/JSON", AndroidHTTPClient.mimeType("application/JSON; charset=utf-8"));
        assertEquals("text/plain", AndroidHTTPClient.mimeType(" text/plain "));
        assertNull(AndroidHTTPClient.mimeType(""));
        assertNull(AndroidHTTPClient.mimeType(null));
    }

    @Test
    public void aMalformedUrlThrowsSynchronously() {
        try {
            client(DefaultHTTPClientConfig.create()).get("http://bad host/x", null, null);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }

    // A server that accepts TCP and never answers the TLS handshake: Apache bounds the handshake by
    // the connect timeout and retries; so does this client.
    @Test
    public void aStalledTlsHandshakeTimesOutAndIsRetried() throws Exception {
        final ServerSocket stalled = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final List<Socket> accepted = Collections.synchronizedList(new ArrayList<Socket>());
        final Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stalled.isClosed()) {
                    try {
                        accepted.add(stalled.accept());
                    } catch (IOException e) {
                        return;
                    }
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        try {
            final long start = System.nanoTime();
            final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setConnectTimeout(300)
                    .setMaxRetries(1)).get("https://127.0.0.1:" + stalled.getLocalPort() + "/x", null, null));
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(String.valueOf(failure), failure instanceof java.net.SocketTimeoutException);
            assertTrue("took " + elapsedMs + " ms", elapsedMs < 5000);
            assertEquals(2, accepted.size());
        } finally {
            stalled.close();
            for (final Socket socket : accepted) {
                socket.close();
            }
        }
    }

    // The handshake timeout ends with the handshake: a TLS response slower than the connect
    // timeout still arrives, as Apache sets no response timeout.
    @Test
    public void aSlowTlsResponseIsNotCutByTheHandshakeTimeout() throws Exception {
        final ServerSocket tls = tlsServer();
        final AtomicInteger connections = new AtomicInteger();
        serveTls(tls, connections, new AtomicInteger(), 0, 900);
        try {
            final HTTPClient.Response response = await(client(DefaultHTTPClientConfig.create()
                    .setConnectTimeout(300).setMaxRetries(0).setSecurityProvider(trustingProvider()))
                    .get("https://127.0.0.1:" + tls.getLocalPort() + "/x", null, null));
            assertEquals(200, response.getStatusCode());
            assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), response.getContent());
        } finally {
            tls.close();
        }
    }

    // A GET whose kept-alive connection drops is sent again on a new connection inside
    // getResponseCode() (the JDK's HttpURLConnection does this; Robolectric runs it with Conscrypt
    // TLS). That connection's handshake is bounded too, and its slow response arrives.
    // HandshakeTimeoutSocketFactoryTest covers the request's own connection when the listener runs
    // late, as on the JDK.
    @Test
    public void aResentGetOnANewTlsConnectionIsNotCutByTheHandshakeTimeout() throws Exception {
        final ServerSocket tls = tlsServer();
        final AtomicInteger connections = new AtomicInteger();
        // The first connection answers one request keep-alive, then drops the second; the second
        // connection answers after 900 ms.
        final AtomicInteger dropped = new AtomicInteger();
        serveTls(tls, connections, dropped, 1, 900);
        try {
            final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create()
                    .setConnectTimeout(300).setMaxRetries(0).setSecurityProvider(trustingProvider()));
            final String url = "https://127.0.0.1:" + tls.getLocalPort() + "/x";
            assertEquals(200, await(http.get(url, null, null)).getStatusCode());
            assertEquals(200, await(http.get(url, null, null)).getStatusCode());
            // The second GET went out on the kept-alive first connection, which dropped it, and was
            // resent on a second one.
            assertEquals(1, dropped.get());
            assertEquals(2, connections.get());
        } finally {
            tls.close();
        }
    }

    private static char[] testPassword() {
        return "changeit".toCharArray();
    }

    private static java.security.KeyStore testKeyStore() throws Exception {
        final java.security.KeyStore keys = java.security.KeyStore.getInstance("PKCS12");
        try (InputStream in = AndroidHTTPClientTest.class.getClassLoader().getResourceAsStream("tls/localhost.p12")) {
            keys.load(in, testPassword());
        }
        return keys;
    }

    static ServerSocket tlsServer() throws Exception {
        final javax.net.ssl.KeyManagerFactory keyManagers = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(testKeyStore(), testPassword());
        final javax.net.ssl.SSLContext serverTls = javax.net.ssl.SSLContext.getInstance("TLS");
        serverTls.init(keyManagers.getKeyManagers(), null, null);
        return serverTls.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    // Serves "ok" keep-alive. The first connection drops its request number dropAfter + 1 unanswered
    // (0: never) and counts it in dropped; later connections answer after delayMs (the first
    // connection too, when dropAfter is 0).
    private static void serveTls(final ServerSocket tls, final AtomicInteger connections,
            final AtomicInteger dropped, final int dropAfter, final long delayMs) {
        final Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!tls.isClosed()) {
                    final Socket socket;
                    try {
                        socket = tls.accept();
                    } catch (IOException e) {
                        return;
                    }
                    final int number = connections.incrementAndGet();
                    final Thread handler = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try (Socket client = socket) {
                                final InputStream in = client.getInputStream();
                                int requests = 0;
                                while (true) {
                                    String line = Server.readLine(in);
                                    if (line == null) {
                                        return;
                                    }
                                    while ((line = Server.readLine(in)) != null && !line.isEmpty()) {
                                    }
                                    requests++;
                                    if (number == 1 && dropAfter > 0 && requests == dropAfter + 1) {
                                        dropped.incrementAndGet();
                                        return;
                                    }
                                    if (number > 1 || dropAfter == 0) {
                                        Thread.sleep(delayMs);
                                    }
                                    client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                                            .getBytes(StandardCharsets.ISO_8859_1));
                                    client.getOutputStream().flush();
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    });
                    handler.setDaemon(true);
                    handler.start();
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    // A provider whose TLS context trusts the test certificate.
    static Provider trustingProvider() throws Exception {
        final javax.net.ssl.TrustManagerFactory trustManagers = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(testKeyStore());
        return new Provider("ABSmartlyTestTrust", 1.0, "trusts the test certificate") {
            {
                putService(new Service(this, "SSLContext", "TLS", TrustingSslContextSpi.class.getName(), null, null) {
                    @Override
                    public Object newInstance(Object constructorParameter) {
                        return new TrustingSslContextSpi(trustManagers.getTrustManagers());
                    }
                });
            }
        };
    }

    /** The platform's TLS context with the given trust managers. */
    public static final class TrustingSslContextSpi extends javax.net.ssl.SSLContextSpi {
        private final javax.net.ssl.SSLContext delegate;

        TrustingSslContextSpi(javax.net.ssl.TrustManager[] trustManagers) {
            try {
                delegate = javax.net.ssl.SSLContext.getInstance("TLS");
                delegate.init(null, trustManagers, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        protected void engineInit(javax.net.ssl.KeyManager[] km, javax.net.ssl.TrustManager[] tm,
                java.security.SecureRandom sr) {
        }

        @Override
        protected javax.net.ssl.SSLSocketFactory engineGetSocketFactory() {
            return delegate.getSocketFactory();
        }

        @Override
        protected javax.net.ssl.SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
        }

        @Override
        protected javax.net.ssl.SSLEngine engineCreateSSLEngine() {
            return delegate.createSSLEngine();
        }

        @Override
        protected javax.net.ssl.SSLEngine engineCreateSSLEngine(String host, int port) {
            return delegate.createSSLEngine(host, port);
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }
    }

    // A non-routable address leaves the connection attempt unanswered; the connect timeout ends
    // it. Where the network rejects the address at once instead, there is nothing to time, and
    // the test only checks that the request fails.
    @Test
    public void theConnectTimeoutApplies() throws Exception {
        final String url = "http://10.255.255.1:81/x";
        final long start = System.nanoTime();
        final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setConnectTimeout(300)
                .setMaxRetries(0)).get(url, null, null));
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(String.valueOf(failure), failure instanceof IOException);
        assertTrue("took " + elapsedMs + " ms", elapsedMs < 3000);
    }

    @Test
    public void theConnectTimeoutIsPassedToTheConnection() throws Exception {
        final java.net.HttpURLConnection[] opened = new java.net.HttpURLConnection[1];
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(java.net.URL u) throws IOException {
                opened[0] = (java.net.HttpURLConnection) new java.net.URL(u.toString()).openConnection();
                return opened[0];
            }
        };
        server.replies.add(Reply.of(200, "OK", null, ""));
        client = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setConnectTimeout(1234), handler);
        await(client.get(server.url("/x"), null, null));
        assertEquals(1234, opened[0].getConnectTimeout());
        assertEquals(0, opened[0].getReadTimeout());
    }

    // The TLS socket factory comes from the configured provider, not the platform default.
    @Test
    public void theSecurityProvidersSocketFactoryIsUsed() throws Exception {
        final String marker = "the configured provider's socket factory was used";
        final Provider provider = new Provider("ABSmartlyTestTLS2", 1.0, "test TLS provider") {
            {
                putService(new Service(this, "SSLContext", "TLS", MarkerSslContextSpi.class.getName(), null, null) {
                    @Override
                    public Object newInstance(Object constructorParameter) {
                        return new MarkerSslContextSpi(marker);
                    }
                });
            }
        };
        final ServerSocket tls = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        try {
            final Throwable failure = failure(client(DefaultHTTPClientConfig.create().setSecurityProvider(provider)
                    .setMaxRetries(0)).get("https://127.0.0.1:" + tls.getLocalPort() + "/x", null, null));
            boolean found = false;
            for (Throwable t = failure; t != null; t = t.getCause()) {
                found |= t.getMessage() != null && t.getMessage().contains(marker);
            }
            assertTrue("the configured provider was not used: " + failure, found);
        } finally {
            tls.close();
        }
    }

    public static final class MarkerSslContextSpi extends javax.net.ssl.SSLContextSpi {
        private final String marker;

        MarkerSslContextSpi(String marker) {
            this.marker = marker;
        }

        @Override
        protected void engineInit(javax.net.ssl.KeyManager[] km, javax.net.ssl.TrustManager[] tm,
                java.security.SecureRandom sr) {
        }

        @Override
        protected javax.net.ssl.SSLSocketFactory engineGetSocketFactory() {
            return new javax.net.ssl.SSLSocketFactory() {
                @Override
                public String[] getDefaultCipherSuites() {
                    return new String[0];
                }

                @Override
                public String[] getSupportedCipherSuites() {
                    return new String[0];
                }

                @Override
                public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
                    throw new IOException(marker);
                }

                @Override
                public Socket createSocket(String host, int port) throws IOException {
                    throw new IOException(marker);
                }

                @Override
                public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
                        throws IOException {
                    throw new IOException(marker);
                }

                @Override
                public Socket createSocket(InetAddress host, int port) throws IOException {
                    throw new IOException(marker);
                }

                @Override
                public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                        throws IOException {
                    throw new IOException(marker);
                }
            };
        }

        @Override
        protected javax.net.ssl.SSLServerSocketFactory engineGetServerSocketFactory() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected javax.net.ssl.SSLEngine engineCreateSSLEngine() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected javax.net.ssl.SSLEngine engineCreateSSLEngine(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetServerSessionContext() {
            return null;
        }

        @Override
        protected javax.net.ssl.SSLSessionContext engineGetClientSessionContext() {
            return null;
        }
    }

    @Test
    public void aNegativeTimeoutIsRejected() {
        try {
            AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setConnectTimeout(-1));
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
        try {
            AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setConnectionRequestTimeout(-1));
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void theSecurityProviderIsUsedForTls() {
        final String marker = "test provider asked for an SSLContext";
        final Provider provider = new Provider("ABSmartlyTestTLS", 1.0, "test TLS provider") {
            {
                putService(new Service(this, "SSLContext", "TLS", "unused", null, null) {
                    @Override
                    public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
                        throw new NoSuchAlgorithmException(marker);
                    }
                });
            }
        };
        try {
            AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setSecurityProvider(provider));
            fail("expected SecurityException");
        } catch (SecurityException e) {
            assertEquals("Error initializing SSL context", e.getMessage());
            boolean found = false;
            for (Throwable t = e; t != null; t = t.getCause()) {
                found |= t.getMessage() != null && t.getMessage().contains(marker);
            }
            assertTrue("the configured provider was not used: " + e, found);
        }
    }

    @Test
    public void aRequestAfterCloseIsCancelled() throws Exception {
        client(DefaultHTTPClientConfig.create()).close();
        final Throwable failure = failure(client.get(server.url("/x"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertEquals("Request execution cancelled", failure.getMessage());
        assertTrue(server.arrivals.isEmpty());
    }

    @Test
    public void aRetryAfterCloseIsCancelled() throws Exception {
        // The first attempt gets a 503 while the client closes; the retry is not sent.
        server.replies.add(Reply.of(503, "Service Unavailable", null, "").delayed(300));
        final CompletableFuture<HTTPClient.Response> future = client(DefaultHTTPClientConfig.create()
                .setRetryInterval(2000)).get(server.url("/x"), null, null);
        server.next();
        client.close();
        final Throwable failure = failure(future);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertEquals(1, server.arrivals.size());
    }

    @Test
    public void closeCancelsARequestStillInProgressAfterTheGracePeriod() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, "late").delayed(5000));
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(0));
        http.closeGraceMs = 200;
        final CompletableFuture<HTTPClient.Response> future = http.get(server.url("/x"), null, null);
        server.next();
        final long start = System.nanoTime();
        http.close();
        final Throwable failure = failure(future);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000);
    }

    // A response whose headers and first body byte arrived, and whose body then stalls: the JDK's
    // disconnect() waits for that read, so the forced close neither waits for it nor reports the
    // response that arrives afterwards.
    @Test
    public void aForcedCloseDuringABodyReadReturnsOnTimeAndCancelsTheRequest() throws Exception {
        final ServerSocket stalling = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final java.util.concurrent.CountDownLatch firstByte = new java.util.concurrent.CountDownLatch(1);
        final Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try (Socket socket = stalling.accept()) {
                    final InputStream in = socket.getInputStream();
                    String line;
                    while ((line = Server.readLine(in)) != null && !line.isEmpty()) {
                    }
                    final OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nx".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    firstByte.countDown();
                    Thread.sleep(3000);
                    out.write("123456789".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (Exception ignored) {
                }
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        try {
            final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(0));
            http.closeGraceMs = 200;
            final CompletableFuture<HTTPClient.Response> future =
                    http.get("http://127.0.0.1:" + stalling.getLocalPort() + "/x", null, null);
            assertTrue(firstByte.await(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            final long start = System.nanoTime();
            http.close();
            final long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("close() took " + closeMs + " ms", closeMs < 1500);
            final Throwable failure = failure(future);
            assertTrue(String.valueOf(failure), failure instanceof CancellationException);
            // The response that completes later does not turn the request into a success.
            serverThread.join(5000);
            Thread.sleep(200);
            assertTrue(future.isCompletedExceptionally());
        } finally {
            stalling.close();
        }
    }

    // As Apache's close cancels a scheduled retry, close() ends a retry wait at once instead of
    // waiting out the grace period for it.
    @Test
    public void aRetryWaitingWhenCloseIsCalledIsNotSent() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(1).setRetryInterval(5000));
        final CompletableFuture<HTTPClient.Response> future = http.get(server.url("/x"), null, null);
        server.next();
        Thread.sleep(150);
        final long start = System.nanoTime();
        http.close();
        final long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        final Throwable failure = failure(future);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertTrue("close() took " + closeMs + " ms", closeMs < 1000);
        Thread.sleep(300);
        assertEquals(1, server.arrivals.size());
    }

    @Test
    public void closeWaitsForARequestInProgress() throws Exception {
        server.replies.add(Reply.of(200, "OK", null, "late").delayed(300));
        final CompletableFuture<HTTPClient.Response> future = client(DefaultHTTPClientConfig.create())
                .get(server.url("/x"), null, null);
        server.next();
        client.close();
        assertEquals(200, await(future).getStatusCode());
    }

    // A request waiting for a busy route holds no share of the total limit, so requests to other
    // routes still get a connection, as with Apache's pool.
    @Test
    public void requestsWaitingForABusyRouteDoNotBlockOtherRoutes() throws Exception {
        // Long enough that the waiters cannot time out and free the total before /other is sent.
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setConnectionRequestTimeout(30000));
        final ServerSocket stalled = new ServerSocket(0, 300, InetAddress.getLoopbackAddress());
        final List<Socket> held = Collections.synchronizedList(new ArrayList<Socket>());
        final Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stalled.isClosed()) {
                    try {
                        held.add(stalled.accept());
                    } catch (IOException e) {
                        return;
                    }
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        try {
            // 20 requests hold the stalled route's connections and 200 more wait for it.
            final List<CompletableFuture<HTTPClient.Response>> waiting = new ArrayList<>();
            for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_TOTAL + AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                waiting.add(http.get("http://127.0.0.1:" + stalled.getLocalPort() + "/x", null, null));
            }
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (held.size() < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, held.size());
            // The other 200 are waiting for the route, not still on their way to the pool.
            awaitWaiting(http, AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
            server.replies.add(Reply.of(200, "OK", null, ""));
            assertEquals(200, http.get(server.url("/other"), null, null).get(5, TimeUnit.SECONDS).getStatusCode());
        } finally {
            stalled.close();
            synchronized (held) {
                for (final Socket socket : held) {
                    socket.close();
                }
            }
        }
    }

    // Without a connection request timeout, a request waits for its route and is sent as soon as a
    // connection is released.
    @Test
    public void aRequestWaitingWithoutATimeoutGetsAReleasedConnection() throws Exception {
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setConnectionRequestTimeout(0));
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int i = 0; i <= AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            server.replies.add(Reply.of(200, "OK", null, "").delayed(300));
            requests.add(http.get(server.url("/x"), null, null));
        }
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(200, request.get(10, TimeUnit.SECONDS).getStatusCode());
        }
    }

    // A request that has its connection lease when close() gives up on it is refused rather than
    // left running on a connection close() never sees.
    @Test
    public void aRequestPastItsLeaseAtCloseIsCancelled() throws Exception {
        final java.util.concurrent.CountDownLatch opening = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch closedNow = new java.util.concurrent.CountDownLatch(1);
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(java.net.URL url) throws IOException {
                opening.countDown();
                try {
                    closedNow.await();
                } catch (InterruptedException e) {
                    // close() interrupts the worker after the grace period; keep going, as a
                    // blocking connection open would.
                }
                return new java.net.URL(url.toString()).openConnection();
            }
        };
        final AndroidHTTPClient http = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0), handler);
        http.closeGraceMs = 50;
        final CompletableFuture<HTTPClient.Response> request = http.get(server.url("/x"), null, null);
        try {
            assertTrue(opening.await(5, TimeUnit.SECONDS));
        } finally {
            http.close();
            closedNow.countDown();
        }
        final Throwable failure = failure(request);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertTrue(server.arrivals.isEmpty());
    }

    // A forced close also cancels a request that registered its connection but has not connected:
    // disconnect() cannot stop it, so it is refused once connected.
    @Test
    public void aRequestConnectingAtForcedCloseIsCancelled() throws Exception {
        final java.util.concurrent.CountDownLatch connecting = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch closedNow = new java.util.concurrent.CountDownLatch(1);
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(final java.net.URL url) throws IOException {
                final java.net.HttpURLConnection real = (java.net.HttpURLConnection) new java.net.URL(url.toString())
                        .openConnection();
                return new java.net.HttpURLConnection(url) {
                    @Override
                    public void connect() throws IOException {
                        connecting.countDown();
                        try {
                            closedNow.await();
                        } catch (InterruptedException e) {
                            // close() interrupts the worker; a blocking connect would go on.
                        }
                        real.connect();
                        connected = true;
                    }

                    @Override
                    public int getResponseCode() throws IOException {
                        return real.getResponseCode();
                    }

                    @Override
                    public InputStream getInputStream() throws IOException {
                        return real.getInputStream();
                    }

                    @Override
                    public void disconnect() {
                        real.disconnect();
                    }

                    @Override
                    public boolean usingProxy() {
                        return false;
                    }
                };
            }
        };
        final AndroidHTTPClient http = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0), handler);
        http.closeGraceMs = 50;
        server.replies.add(Reply.of(200, "OK", null, ""));
        final CompletableFuture<HTTPClient.Response> request = http.get(server.url("/x"), null, null);
        try {
            assertTrue(connecting.await(5, TimeUnit.SECONDS));
        } finally {
            http.close();
            closedNow.countDown();
        }
        final Throwable failure = failure(request);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertTrue(server.arrivals.isEmpty());
    }

    // A request still connecting when close() starts completes within the grace period: only the
    // forced close cancels it.
    @Test
    public void aRequestConnectingDuringTheGracePeriodCompletes() throws Exception {
        final java.util.concurrent.CountDownLatch connecting = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch proceed = new java.util.concurrent.CountDownLatch(1);
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(final java.net.URL url) throws IOException {
                final java.net.HttpURLConnection real = (java.net.HttpURLConnection) new java.net.URL(url.toString())
                        .openConnection();
                return new java.net.HttpURLConnection(url) {
                    @Override
                    public void connect() throws IOException {
                        connecting.countDown();
                        try {
                            proceed.await();
                        } catch (InterruptedException e) {
                            throw new IOException(e);
                        }
                        real.connect();
                        connected = true;
                    }

                    @Override
                    public int getResponseCode() throws IOException {
                        return real.getResponseCode();
                    }

                    @Override
                    public InputStream getInputStream() throws IOException {
                        return real.getInputStream();
                    }

                    @Override
                    public void disconnect() {
                        real.disconnect();
                    }

                    @Override
                    public boolean usingProxy() {
                        return false;
                    }
                };
            }
        };
        final AndroidHTTPClient http = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0), handler);
        http.closeGraceMs = 30000;
        server.replies.add(Reply.of(200, "OK", null, ""));
        final CompletableFuture<HTTPClient.Response> request = http.get(server.url("/x"), null, null);
        final Thread closer = new Thread(new Runnable() {
            @Override
            public void run() {
                http.close();
            }
        });
        try {
            assertTrue(connecting.await(5, TimeUnit.SECONDS));
            closer.start();
            // close() is in its grace period once it waits for the request.
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (closer.getState() != Thread.State.TIMED_WAITING) {
                assertTrue("close() did not start waiting", System.nanoTime() < until);
                Thread.sleep(5);
            }
        } finally {
            proceed.countDown();
        }
        assertEquals(200, await(request).getStatusCode());
        closer.join(10000);
        assertFalse(closer.isAlive());
    }

    // A connection handler whose requests answer 204 once the test lets requests to their host,
    // recording the order in which they open, so a test controls how long each lease is held.
    static final class HeldConnections extends java.net.URLStreamHandler {
        final List<String> opened = Collections.synchronizedList(new ArrayList<String>());
        private final Map<String, java.util.concurrent.Semaphore> answers = new java.util.HashMap<>();

        synchronized java.util.concurrent.Semaphore answers(String host) {
            java.util.concurrent.Semaphore semaphore = answers.get(host);
            if (semaphore == null) {
                semaphore = new java.util.concurrent.Semaphore(0);
                answers.put(host, semaphore);
            }
            return semaphore;
        }

        @Override
        protected java.net.URLConnection openConnection(final java.net.URL url) {
            opened.add(url.getHost() + url.getPath());
            return new java.net.HttpURLConnection(url) {
                @Override
                public void connect() {
                    connected = true;
                }

                @Override
                public int getResponseCode() throws IOException {
                    try {
                        if (!answers(url.getHost()).tryAcquire(20, TimeUnit.SECONDS)) {
                            throw new IOException("not answered");
                        }
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                    return 204;
                }

                @Override
                public void disconnect() {
                }

                @Override
                public boolean usingProxy() {
                    return false;
                }
            };
        }

        void awaitOpened(int count) throws InterruptedException {
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (opened.size() < count && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertEquals(count, opened.size());
        }
    }

    // Waits until the client has this many requests queued for a connection.
    static void awaitWaiting(AndroidHTTPClient http, int count) throws InterruptedException {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (http.waitingCount() != count && System.nanoTime() < until) {
            Thread.sleep(2);
        }
        assertEquals(count, http.waitingCount());
    }

    private AndroidHTTPClient heldClient(HeldConnections held, long connectionRequestTimeoutMs) {
        client = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0)
                .setConnectionRequestTimeout(connectionRequestTimeoutMs), held);
        return client;
    }

    // Requests waiting for a route get its connections in arrival order, as Apache's pool serves
    // its pending requests.
    @Test
    public void waitingRequestsAreServedInArrivalOrder() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            requests.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (int i = 0; i < 10; ++i) {
            requests.add(http.get("http://a.test/w" + i, null, null));
            // Each joins the queue before the next arrives.
            awaitWaiting(http, i + 1);
        }
        for (int i = 0; i < 10; ++i) {
            held.answers("a.test").release();
            held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + i + 1);
        }
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(204, await(request).getStatusCode());
        }
        final List<String> waiters = held.opened.subList(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, held.opened.size());
        for (int i = 0; i < 10; ++i) {
            assertEquals("a.test/w" + i, waiters.get(i));
        }
    }

    // At most 200 connections in total: a request to an idle route waits while 200 are leased.
    @Test
    public void theTotalLimitHoldsARequestToAnIdleRoute() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int route = 0; route < AndroidHTTPClient.MAX_CONNECTIONS_TOTAL / AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++route) {
            for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                requests.add(http.get("http://r" + route + ".test/x", null, null));
            }
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
        requests.add(http.get("http://idle.test/x", null, null));
        // Queued by the total limit while all 200 connections are in use.
        awaitWaiting(http, 1);
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL, held.opened.size());
        held.answers("r0.test").release();
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL + 1);
        assertEquals("idle.test/x", held.opened.get(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL));
        for (int route = 0; route < AndroidHTTPClient.MAX_CONNECTIONS_TOTAL / AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++route) {
            held.answers("r" + route + ".test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        }
        held.answers("idle.test").release();
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(204, await(request).getStatusCode());
        }
    }

    // A connection released on route B goes to B's waiter, though a waiter for busy route A came
    // first.
    @Test
    public void aReleasedConnectionGoesToAWaiterOfItsRoute() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            requests.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        final CompletableFuture<HTTPClient.Response> b = http.get("http://b.test/first", null, null);
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        for (int i = 1; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            requests.add(http.get("http://b.test/busy", null, null));
        }
        held.awaitOpened(2 * AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        requests.add(http.get("http://a.test/waiting", null, null));
        awaitWaiting(http, 1);
        requests.add(http.get("http://b.test/waiting", null, null));
        awaitWaiting(http, 2);
        // Answer one B request: its connection must go to B's waiter, though A's came first.
        held.answers("b.test").release();
        held.awaitOpened(2 * AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        assertEquals("b.test/waiting", held.opened.get(2 * AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE));
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        held.answers("b.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertEquals(204, await(b).getStatusCode());
    }

    // A connection that frees room on the total serves every waiter that now has room, on any
    // route, not only the first.
    @Test
    public void freedTotalRoomServesWaitersOnSeveralRoutes() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final int routes = AndroidHTTPClient.MAX_CONNECTIONS_TOTAL / AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE;
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int route = 0; route < routes; ++route) {
            for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                requests.add(http.get("http://r" + route + ".test/x", null, null));
            }
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
        // Waiters on two idle routes, held by the total only.
        requests.add(http.get("http://p.test/x", null, null));
        requests.add(http.get("http://q.test/x", null, null));
        awaitWaiting(http, 2);
        // Two connections end at once: both waiters must be sent.
        held.answers("r0.test").release(2);
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL + 2);
        for (int route = 0; route < routes; ++route) {
            held.answers("r" + route + ".test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        }
        held.answers("p.test").release();
        held.answers("q.test").release();
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertEquals(0, http.leasedCount());
    }

    // A waiter past its deadline is not granted a freed connection, even before it wakes to time
    // out, as Apache's pool drops expired pending requests; the next waiter gets it.
    @Test
    public void anExpiredWaiterIsNotGrantedAConnection() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final List<CompletableFuture<HTTPClient.Response>> busy = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            busy.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        // An expired waiter that has not woken yet, ahead of a live one.
        http.queueExpiredWaiterForTests("a.test");
        final CompletableFuture<HTTPClient.Response> live = http.get("http://a.test/live", null, null);
        awaitWaiting(http, 2);
        held.answers("a.test").release();
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        assertEquals("a.test/live", held.opened.get(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE));
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        assertEquals(204, await(live).getStatusCode());
        for (final CompletableFuture<HTTPClient.Response> request : busy) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertEquals(0, http.leasedCount());
    }

    // With the default connection request timeout, a waiter that has not reached its deadline gets
    // the released connection.
    @Test
    public void aWaiterWithTheDefaultTimeoutGetsAReleasedConnection() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setMaxRetries(0), held);
        client = http;
        final List<CompletableFuture<HTTPClient.Response>> busy = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            busy.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        final CompletableFuture<HTTPClient.Response> waiting = http.get("http://a.test/waiting", null, null);
        awaitWaiting(http, 1);
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        assertEquals(204, await(waiting).getStatusCode());
        for (final CompletableFuture<HTTPClient.Response> request : busy) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertEquals(0, http.leasedCount());
    }

    // Requests that time out waiting leave the queue, so the connections freed later are not
    // granted to them and lost.
    @Test
    public void timedOutWaitersLeaveNoLeaseBehind() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 50);
        final List<CompletableFuture<HTTPClient.Response>> busy = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            busy.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (int i = 0; i < 5; ++i) {
            final Throwable failure = failure(http.get("http://a.test/late", null, null));
            assertTrue(String.valueOf(failure), failure instanceof TimeoutException);
        }
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        for (final CompletableFuture<HTTPClient.Response> request : busy) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertEquals(0, http.leasedCount());
        assertEquals(204, await(http.get("http://a.test/after", null, null)).getStatusCode());
    }

    // A request waiting for a connection holds no thread: 200 requests queued behind a busy route
    // add no exchange threads to the 20 that hold its connections, as Apache's pool keeps pending
    // leases in a queue. A release still hands the connection to the next waiter in order.
    @Test
    public void waitingRequestsHoldNoThread() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final int threadsBefore = Thread.activeCount();
        final List<CompletableFuture<HTTPClient.Response>> requests = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + AndroidHTTPClient.MAX_CONNECTIONS_TOTAL; ++i) {
            requests.add(http.get("http://a.test/x" + i, null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        awaitWaiting(http, AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, http.exchangeThreads());
        assertTrue("threads grew by " + (Thread.activeCount() - threadsBefore),
                Thread.activeCount() - threadsBefore <= AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 2);
        held.answers("a.test").release(5);
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 5);
        awaitWaiting(http, AndroidHTTPClient.MAX_CONNECTIONS_TOTAL - 5);
        // The first five waiters got the five connections (their exchanges run on five threads, so
        // they open in any order; waitingRequestsAreServedInArrivalOrder pins the order).
        final java.util.Set<String> served = new java.util.HashSet<>(held.opened.subList(
                AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 5));
        final java.util.Set<String> expected = new java.util.HashSet<>();
        for (int i = 0; i < 5; ++i) {
            expected.add("a.test/x" + (AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + i));
        }
        assertEquals(expected, served);
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL + AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (final CompletableFuture<HTTPClient.Response> request : requests) {
            assertEquals(204, await(request).getStatusCode());
        }
        assertTrue(http.exchangeThreads() <= AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
        assertEquals(0, http.leasedCount());
    }

    // A request that passed its closed check just before close() dropped the waiters is refused
    // when it reaches the lease, rather than queued where nothing would cancel it and close() would
    // wait out the grace period.
    @Test
    public void aRequestReachingTheLeaseAfterCloseDroppedTheWaitersIsRefused() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        http.closeGraceMs = 30000;
        final List<CompletableFuture<HTTPClient.Response>> busy = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            busy.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        final java.util.concurrent.CountDownLatch atLease = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch proceed = new java.util.concurrent.CountDownLatch(1);
        http.beforeLeaseForTests = new Runnable() {
            @Override
            public void run() {
                atLease.countDown();
                try {
                    proceed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        final java.util.concurrent.atomic.AtomicReference<CompletableFuture<HTTPClient.Response>> late =
                new java.util.concurrent.atomic.AtomicReference<>();
        final Thread requester = new Thread(new Runnable() {
            @Override
            public void run() {
                late.set(http.get("http://a.test/late", null, null));
            }
        });
        requester.start();
        assertTrue(atLease.await(5, TimeUnit.SECONDS));
        http.beforeLeaseForTests = null;
        final Thread closer = new Thread(new Runnable() {
            @Override
            public void run() {
                http.close();
            }
        });
        closer.start();
        // close() has dropped the waiters once it waits for the busy requests.
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (closer.getState() != Thread.State.TIMED_WAITING) {
            assertTrue("close() did not start waiting", System.nanoTime() < until);
            Thread.sleep(5);
        }
        proceed.countDown();
        requester.join(5000);
        final Throwable failure = failure(late.get());
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        assertEquals(0, http.waitingCount());
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (final CompletableFuture<HTTPClient.Response> request : busy) {
            assertEquals(204, await(request).getStatusCode());
        }
        closer.join(10000);
        assertFalse(closer.isAlive());
        assertEquals(0, http.leasedCount());
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, held.opened.size());
    }

    // close() cancels the requests waiting for a connection at once instead of waiting out the
    // grace period for them.
    @Test
    public void closeCancelsTheWaitingRequestsAtOnce() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        http.closeGraceMs = 30000;
        final List<CompletableFuture<HTTPClient.Response>> busy = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            busy.add(http.get("http://a.test/busy", null, null));
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        final CompletableFuture<HTTPClient.Response> waiting = http.get("http://a.test/waiting", null, null);
        awaitWaiting(http, 1);
        final Thread closer = new Thread(new Runnable() {
            @Override
            public void run() {
                http.close();
            }
        });
        closer.start();
        final Throwable failure = failure(waiting);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        // The busy requests finish within the grace period, and close() returns.
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        for (final CompletableFuture<HTTPClient.Response> request : busy) {
            assertEquals(204, await(request).getStatusCode());
        }
        closer.join(10000);
        assertFalse(closer.isAlive());
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE, held.opened.size());
    }

    // Holds the completing thread in a callback until released, as an application callback might.
    private static CompletableFuture<HTTPClient.Response> blockingCallback(CompletableFuture<HTTPClient.Response> future,
            final java.util.concurrent.CountDownLatch entered, final java.util.concurrent.CountDownLatch release) {
        future.whenComplete(new java.util.function.BiConsumer<HTTPClient.Response, Throwable>() {
            @Override
            public void accept(HTTPClient.Response response, Throwable failure) {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        });
        return future;
    }

    // An application callback that blocks does not hold close(): the callbacks do not run on the
    // closing thread, so the other waiting request is cancelled and close() returns on time.
    @Test
    public void aBlockingCallbackDoesNotHoldClose() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        http.closeGraceMs = 200;
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                http.get("http://a.test/busy", null, null);
            }
            held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
            blockingCallback(http.get("http://a.test/first", null, null), entered, release);
            awaitWaiting(http, 1);
            final CompletableFuture<HTTPClient.Response> second = http.get("http://a.test/second", null, null);
            awaitWaiting(http, 2);
            final long start = System.nanoTime();
            http.close();
            final long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("close() took " + closeMs + " ms", closeMs < 3000);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            final Throwable failure = failure(second);
            assertTrue(String.valueOf(failure), failure instanceof CancellationException);
        } finally {
            release.countDown();
        }
    }

    // An application callback that blocks on a lease timeout does not hold the timer: the next
    // request's lease timeout still ends on time.
    @Test
    public void aBlockingCallbackDoesNotHoldTheLeaseTimer() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 100);
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                http.get("http://a.test/busy", null, null);
            }
            held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
            final CompletableFuture<HTTPClient.Response> first =
                    blockingCallback(http.get("http://a.test/first", null, null), entered, release);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(first.isCompletedExceptionally());
            final long start = System.nanoTime();
            final CompletableFuture<HTTPClient.Response> second = http.get("http://a.test/second", null, null);
            final Throwable failure = failure(second);
            final long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(String.valueOf(failure), failure instanceof TimeoutException);
            assertTrue("the lease timeout took " + waitedMs + " ms", waitedMs < 3000);
        } finally {
            release.countDown();
            held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        }
    }

    // A request is completed once. Its response arrives just before the forced close, which
    // cancels it while the exchange is on its way to complete it: the cancellation wins, and the
    // response is dropped rather than completing the future a second time.
    @Test
    public void aRequestIsCompletedOnlyOnce() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        http.closeGraceMs = 50;
        final List<Runnable> completions = Collections.synchronizedList(new ArrayList<Runnable>());
        http.completionExecutorForTests = new java.util.concurrent.Executor() {
            @Override
            public void execute(Runnable completion) {
                completions.add(completion);
            }
        };
        final java.util.concurrent.CountDownLatch completing = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        // Holds the exchange, the first to complete the request, until close() has cancelled it.
        http.beforeCompleteForTests = new Runnable() {
            @Override
            public void run() {
                if (first.getAndSet(false)) {
                    completing.countDown();
                    // The forced close interrupts this thread; keep holding it until close()
                    // has returned.
                    boolean interrupted = false;
                    while (true) {
                        try {
                            closed.await(10, TimeUnit.SECONDS);
                            break;
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        final CompletableFuture<HTTPClient.Response> future = http.get("http://a.test/x", null, null);
        held.awaitOpened(1);
        held.answers("a.test").release();
        assertTrue(completing.await(5, TimeUnit.SECONDS));
        http.close();
        closed.countDown();
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (http.leasedCount() != 0 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        Thread.sleep(100);
        assertEquals(1, completions.size());
        completions.get(0).run();
        final Throwable failure = failure(future);
        assertTrue(String.valueOf(failure), failure instanceof CancellationException);
    }

    // A request whose future the caller cancelled is not sent again, and close() does not wait
    // for it.
    @Test
    public void aRequestCancelledByTheCallerIsNotRetried() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, "").delayed(300));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(1).setRetryInterval(10));
        http.closeGraceMs = 30000;
        final CompletableFuture<HTTPClient.Response> future = http.get(server.url("/x"), null, null);
        server.next();
        assertTrue(future.cancel(true));
        Thread.sleep(800);
        assertEquals(1, server.arrivals.size());
        final long start = System.nanoTime();
        http.close();
        final long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("close() took " + closeMs + " ms", closeMs < 3000);
    }

    // A request waiting for a connection whose future the caller cancels leaves the queue at
    // once: it is never sent and does not hold the requests behind it.
    @Test
    public void aWaitingRequestCancelledByTheCallerLeavesTheQueue() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            http.get("http://a.test/busy", null, null);
        }
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE);
        final CompletableFuture<HTTPClient.Response> cancelled = http.get("http://a.test/cancelled", null, null);
        awaitWaiting(http, 1);
        final CompletableFuture<HTTPClient.Response> next = http.get("http://a.test/next", null, null);
        awaitWaiting(http, 2);
        assertTrue(cancelled.cancel(true));
        assertEquals(1, http.waitingCount());
        held.answers("a.test").release(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        assertEquals(204, await(next).getStatusCode());
        held.awaitOpened(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1);
        assertEquals("a.test/next", held.opened.get(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE));
        Thread.sleep(100);
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1, held.opened.size());
    }

    // A request whose future the caller cancels as its retry reaches the lease is not sent again
    // and takes no lease.
    @Test
    public void aRequestCancelledAsItsRetryReachesTheLeaseIsNotSent() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        server.replies.add(Reply.of(200, "OK", null, ""));
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(1).setRetryInterval(10));
        final List<CompletableFuture<HTTPClient.Response>> futures =
                Collections.synchronizedList(new ArrayList<CompletableFuture<HTTPClient.Response>>());
        final AtomicInteger leases = new AtomicInteger();
        final java.util.concurrent.CountDownLatch issued = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        http.beforeLeaseForTests = new Runnable() {
            @Override
            public void run() {
                if (leases.incrementAndGet() == 2) {
                    try {
                        issued.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    futures.get(0).cancel(true);
                    cancelled.countDown();
                }
            }
        };
        futures.add(http.get(server.url("/x"), null, null));
        issued.countDown();
        server.next();
        // The retry's hook has cancelled the request, after its lease count went up.
        assertTrue(cancelled.await(10, TimeUnit.SECONDS));
        assertTrue(futures.get(0).isCancelled());
        Thread.sleep(300);
        assertEquals(1, server.arrivals.size());
        assertEquals(0, http.leasedCount());
        assertEquals(0, http.waitingCount());
    }

    // A request whose retry reaches the lease of a full route just as the caller cancels it,
    // after its last check and before it would queue, is not queued behind the route's requests.
    @Test
    public void aRequestCancelledAsItsRetryQueuesForAFullRouteIsNotQueued() throws Exception {
        server.replies.add(Reply.of(503, "Service Unavailable", null, ""));
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            server.replies.add(Reply.of(200, "OK", null, "").delayed(1500));
        }
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setMaxRetries(1).setRetryInterval(10)
                .setConnectionRequestTimeout(0));
        final List<CompletableFuture<HTTPClient.Response>> futures =
                Collections.synchronizedList(new ArrayList<CompletableFuture<HTTPClient.Response>>());
        final AtomicInteger leases = new AtomicInteger();
        final java.util.concurrent.CountDownLatch issued = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        http.beforeLeaseForTests = new Runnable() {
            @Override
            public void run() {
                if (leases.incrementAndGet() != 2) {
                    return;
                }
                // The retry: fill the route, then cancel before this lease takes the lock.
                try {
                    issued.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
                        futures.add(http.get(server.url("/busy"), null, null));
                    }
                    final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (http.leasedCount() < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE && System.nanoTime() < until) {
                        Thread.sleep(1);
                    }
                } catch (InterruptedException ignored) {
                }
                futures.get(0).cancel(true);
                cancelled.countDown();
            }
        };
        futures.add(http.get(server.url("/x"), null, null));
        issued.countDown();
        assertTrue(cancelled.await(10, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertTrue(futures.get(0).isCancelled());
        assertEquals(0, http.waitingCount());
        for (final CompletableFuture<HTTPClient.Response> busy : futures.subList(1, futures.size())) {
            assertEquals(200, await(busy).getStatusCode());
        }
        assertEquals(AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE + 1, server.arrivals.size());
    }

    // A request whose future the caller cancels after its lease was granted, before it is sent,
    // is not sent, and its lease is given back.
    @Test
    public void aRequestCancelledAfterItsLeaseIsGrantedIsNotSent() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 0);
        final List<CompletableFuture<HTTPClient.Response>> futures =
                Collections.synchronizedList(new ArrayList<CompletableFuture<HTTPClient.Response>>());
        final java.util.concurrent.CountDownLatch issued = new java.util.concurrent.CountDownLatch(1);
        http.beforeExchangeForTests = new Runnable() {
            @Override
            public void run() {
                try {
                    issued.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                futures.get(0).cancel(true);
            }
        };
        futures.add(http.get("http://a.test/x", null, null));
        issued.countDown();
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((!futures.get(0).isDone() || http.leasedCount() != 0) && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertTrue(futures.get(0).isCancelled());
        Thread.sleep(200);
        assertEquals(0, held.opened.size());
        assertEquals(0, http.leasedCount());
    }

    // Every lease is given back: more requests than the total limit, one after another, all get a
    // connection.
    @Test
    public void leasesAreReturned() throws Exception {
        final HeldConnections held = new HeldConnections();
        final AndroidHTTPClient http = heldClient(held, 1000);
        for (int route = 0; route < 3; ++route) {
            held.answers("r" + route + ".test").release(AndroidHTTPClient.MAX_CONNECTIONS_TOTAL);
        }
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_TOTAL + 50; ++i) {
            assertEquals(204, await(http.get("http://r" + (i % 3) + ".test/x", null, null)).getStatusCode());
        }
    }

    @Test
    public void theConnectionRequestTimeoutLimitsTheWaitForAConnection() throws Exception {
        // 20 slow requests hold every connection of the route; the 21st cannot get one within the
        // 50 ms connection request timeout and fails without being sent or retried.
        final AndroidHTTPClient http = client(DefaultHTTPClientConfig.create().setConnectionRequestTimeout(50));
        final List<CompletableFuture<HTTPClient.Response>> slow = new ArrayList<>();
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            server.replies.add(Reply.of(200, "OK", null, "").delayed(1500));
            slow.add(http.get(server.url("/slow"), null, null));
        }
        for (int i = 0; i < AndroidHTTPClient.MAX_CONNECTIONS_PER_ROUTE; ++i) {
            server.next();
        }
        final Throwable failure = failure(http.get(server.url("/blocked"), null, null));
        assertTrue(String.valueOf(failure), failure instanceof TimeoutException);
        for (final CompletableFuture<HTTPClient.Response> request : slow) {
            assertEquals(200, await(request).getStatusCode());
        }
        assertFalse(server.received.iterator().hasNext());
    }
}
