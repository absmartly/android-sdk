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

    // Android's connection rejects a status line it cannot parse; that is not retried, as in Apache.
    @Test
    public void aResponseThatIsNotHttpIsNotRetried() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.raw("NOT HTTP AT ALL\r\n"));
        server.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", null, ""));
        try {
            await(client.put(server.url("/x"), null, null, "{}".getBytes(StandardCharsets.UTF_8)));
            org.junit.Assert.fail("expected the response to be rejected");
        } catch (java.util.concurrent.ExecutionException e) {
            org.junit.Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof java.net.ProtocolException);
            org.junit.Assert.assertTrue(e.getCause().getMessage(),
                    e.getCause().getMessage().startsWith("Unexpected status line"));
            org.junit.Assert.assertTrue(String.valueOf(e.getCause().getCause()),
                    e.getCause().getCause() instanceof java.net.ProtocolException);
        }
        assertEquals(1, server.arrivals.size());
    }

    // With an app Authenticator, Android will not resend a streamed PUT for a 401 and fails it;
    // that is not retried, so the publish is sent once, as with Apache.
    @Test
    public void aPutAnsweredWithAnAuthenticationChallengeIsSentOnce() throws Exception {
        java.net.Authenticator.setDefault(new java.net.Authenticator() {
            @Override
            protected java.net.PasswordAuthentication getPasswordAuthentication() {
                return new java.net.PasswordAuthentication("user", "secret".toCharArray());
            }
        });
        try {
            for (int i = 0; i < 4; i++) {
                server.replies.add(AndroidHTTPClientTest.Reply.raw(
                        "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n"));
            }
            try {
                await(client.put(server.url("/x"), null, null, "{}".getBytes(StandardCharsets.UTF_8)));
                org.junit.Assert.fail("expected the request to fail");
            } catch (java.util.concurrent.ExecutionException e) {
                org.junit.Assert.assertTrue(String.valueOf(e.getCause()),
                        e.getCause() instanceof java.net.HttpRetryException);
            }
            assertEquals(1, server.arrivals.size());
        } finally {
            java.net.Authenticator.setDefault(null);
        }
    }

    // Android decodes a host name and maps look-alike characters (fullwidth digits, the ideographic
    // full stop, a soft hyphen) to ASCII; Apache looks the name up as it is, which fails. Neither a
    // URL nor a redirect reaches the mapped host.
    @Test
    public void aLookAlikeHostDoesNotReachTheHostItMapsTo() throws Exception {
        final int port = server.socket.getLocalPort();
        final String[] hosts = {
                "%EF%BC%91%EF%BC%92%EF%BC%97.0.0.1", "127%E3%80%820%E3%80%820%E3%80%821", "127.0.0.1%C2%AD",
        };
        // The raw characters, which a header cannot carry as they are, only in a URL.
        try {
            await(client.get("http://\uFF11\uFF12\uFF17.0.0.1:" + port + "/y", null, null));
            org.junit.Assert.fail("the fullwidth host was answered");
        } catch (java.util.concurrent.ExecutionException e) {
            org.junit.Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof java.net.UnknownHostException);
        }
        for (final String host : hosts) {
            final String url = "http://" + host + ":" + port + "/y";
            try {
                await(client.get(url, null, null));
                org.junit.Assert.fail(url + " was answered");
            } catch (java.util.concurrent.ExecutionException e) {
                org.junit.Assert.assertTrue(url + ": " + e.getCause(), e.getCause() instanceof java.net.UnknownHostException);
            }
            server.replies.add(AndroidHTTPClientTest.Reply.raw("HTTP/1.1 302 Found\r\nLocation: " + url
                    + "\r\nContent-Length: 0\r\n"));
            try {
                await(client.get(server.url("/x"), null, null));
                org.junit.Assert.fail(url + " was followed");
            } catch (java.util.concurrent.ExecutionException e) {
                org.junit.Assert.assertTrue(url + ": " + e.getCause(), e.getCause() instanceof java.net.UnknownHostException);
            }
        }
        // Only the redirecting requests reached the server.
        assertEquals(hosts.length, server.arrivals.size());
    }

    // Android's connection reads past 100 Continue only: it returns a 103 Early Hints as the
    // response and pools the connection at once with the final response unread, where the next
    // request would read it. Requests are not kept alive on Android, so no request reads another's
    // response.
    @Test
    public void connectionsAreNotKeptAlive() throws Exception {
        assertEquals(3, AndroidHTTPClientTest.connectionsForThreeGets(client));
        server.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", null, ""));
        await(client.get(server.url("/x"), null, null));
        assertEquals("close", server.next().header("Connection"));
    }

    // Serves keep-alive; the first response on the first connection is preceded by a 103 Early
    // Hints. Bodies name the connection and request ("c1r0"); requests are counted.
    private static void serveEarlyHints(final java.net.ServerSocket server,
            final java.util.concurrent.atomic.AtomicInteger connections,
            final java.util.concurrent.atomic.AtomicInteger requests) {
        serveEarlyHints(server, connections, requests,
                java.util.Collections.synchronizedList(new java.util.ArrayList<String>()));
    }

    private static void serveEarlyHints(final java.net.ServerSocket server,
            final java.util.concurrent.atomic.AtomicInteger connections,
            final java.util.concurrent.atomic.AtomicInteger requests, final java.util.List<String> connectionHeaders) {
        final Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    final java.net.Socket socket;
                    try {
                        socket = server.accept();
                    } catch (IOException e) {
                        return;
                    }
                    final int number = connections.incrementAndGet();
                    final Thread handler = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try (java.net.Socket client = socket) {
                                final java.io.InputStream in = client.getInputStream();
                                final java.io.OutputStream out = client.getOutputStream();
                                for (int request = 0; ; request++) {
                                    String line = AndroidHTTPClientTest.Server.readLine(in);
                                    if (line == null) {
                                        return;
                                    }
                                    requests.incrementAndGet();
                                    boolean close = false;
                                    int length = 0;
                                    while ((line = AndroidHTTPClientTest.Server.readLine(in)) != null && !line.isEmpty()) {
                                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("connection:")) {
                                            connectionHeaders.add(line.toLowerCase(java.util.Locale.ROOT));
                                        }
                                        close |= line.equalsIgnoreCase("Connection: close");
                                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                                            length = Integer.parseInt(line.substring(15).trim());
                                        }
                                    }
                                    for (int i = 0; i < length; i++) {
                                        in.read();
                                    }
                                    if (number == 1 && request == 0) {
                                        out.write("HTTP/1.1 103 Early Hints\r\nLink: </a.css>; rel=preload\r\n\r\n"
                                                .getBytes(StandardCharsets.ISO_8859_1));
                                    }
                                    final String body = "c" + number + "r" + request;
                                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                                            + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
                                    out.flush();
                                    if (close) {
                                        return;
                                    }
                                }
                            } catch (IOException ignored) {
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

    // A 103 Early Hints is never returned as the response, and the publish it answered is not sent
    // again: the server may have taken its body. The request fails with a ProtocolException, and no
    // later request reads the 200 left behind it.
    private void anEarlyHintsResponseFailsTheRequest(AndroidHTTPClient http, String url) throws Exception {
        anEarlyHintsResponseFailsTheRequest(http, url, null);
    }

    private void anEarlyHintsResponseFailsTheRequest(AndroidHTTPClient http, String url,
            Map<String, String> headers) throws Exception {
        try {
            await(http.put(url, null, headers, "{}".getBytes(StandardCharsets.UTF_8)));
            org.junit.Assert.fail("the 103 was returned as the response");
        } catch (java.util.concurrent.ExecutionException e) {
            org.junit.Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof java.net.ProtocolException);
            assertEquals("Informational response 103 without a final response", e.getCause().getMessage());
        }
        for (int i = 0; i < 2; i++) {
            final HTTPClient.Response response = await(http.get(url, null, headers));
            assertEquals(200, response.getStatusCode());
            assertArrayEquals(("c" + (i + 2) + "r0").getBytes(StandardCharsets.UTF_8), response.getContent());
        }
    }

    @Test
    public void anEarlyHintsResponseFailsTheRequest() throws Exception {
        final java.net.ServerSocket hints = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        serveEarlyHints(hints, new java.util.concurrent.atomic.AtomicInteger(), requests);
        try {
            anEarlyHintsResponseFailsTheRequest(client, "http://127.0.0.1:" + hints.getLocalPort() + "/x");
            assertEquals(3, requests.get());
        } finally {
            hints.close();
        }
    }

    // A caller's own Connection header cannot keep a connection alive on Android, where the next
    // request could read the response a 103 left behind.
    @Test
    public void aCallerConnectionHeaderDoesNotKeepAlive() throws Exception {
        final java.net.ServerSocket hints = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final java.util.List<String> connectionHeaders =
                java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        serveEarlyHints(hints, new java.util.concurrent.atomic.AtomicInteger(),
                new java.util.concurrent.atomic.AtomicInteger(), connectionHeaders);
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Connection", "keep-alive");
        try {
            anEarlyHintsResponseFailsTheRequest(client, "http://127.0.0.1:" + hints.getLocalPort() + "/x", headers);
            assertEquals(java.util.Arrays.asList("connection: close", "connection: close", "connection: close"),
                    connectionHeaders);
        } finally {
            hints.close();
        }
    }

    @Test
    public void anEarlyHintsResponseFailsTheRequestOverTls() throws Exception {
        final java.net.ServerSocket hints = AndroidHTTPClientTest.tlsServer();
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        serveEarlyHints(hints, new java.util.concurrent.atomic.AtomicInteger(), requests);
        final URLStreamHandler handler = (URLStreamHandler) Class.forName("com.android.okhttp.HttpsHandler")
                .getDeclaredConstructor().newInstance();
        final AndroidHTTPClient https = AndroidHTTPClient.create(DefaultHTTPClientConfig.create().setRetryInterval(20)
                .setSecurityProvider(AndroidHTTPClientTest.trustingProvider()), handler);
        try {
            anEarlyHintsResponseFailsTheRequest(https, "https://localhost:" + hints.getLocalPort() + "/x");
            assertEquals(3, requests.get());
        } finally {
            https.close();
            hints.close();
        }
    }

    @Test
    public void anUnsupportedCharsetOnARetriedOrRedirectedResponseIsIgnored() throws Exception {
        server.replies.add(AndroidHTTPClientTest.Reply.of(503, "Busy", "text/plain; charset=no-such-charset", "busy"));
        server.replies.add(AndroidHTTPClientTest.Reply.raw("HTTP/1.1 302 Found\r\nLocation: /moved\r\n"
                + "Content-Type: text/html; charset=no-such-charset\r\nContent-Length: 0\r\n"));
        server.replies.add(AndroidHTTPClientTest.Reply.of(200, "OK", "application/json; charset=utf-8", "{}"));
        final HTTPClient.Response response = await(client.get(server.url("/x"), null, null));
        assertEquals(200, response.getStatusCode());
        assertEquals("application/json", response.getContentType());
        assertEquals("/x", server.next().target);
        assertEquals("/x", server.next().target);
        assertEquals("/moved", server.next().target);
    }

    // A server that accepts TCP and never answers the TLS handshake: the connect timeout ends each
    // attempt and the request is retried, as with Apache.
    @Test
    public void aStalledTlsHandshakeTimesOutAndIsRetried() throws Exception {
        final java.net.ServerSocket stalled = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final java.util.List<java.net.Socket> accepted =
                java.util.Collections.synchronizedList(new java.util.ArrayList<java.net.Socket>());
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
        final URLStreamHandler handler = (URLStreamHandler) Class.forName("com.android.okhttp.HttpsHandler")
                .getDeclaredConstructor().newInstance();
        final AndroidHTTPClient https = AndroidHTTPClient.create(DefaultHTTPClientConfig.create()
                .setConnectTimeout(300).setMaxRetries(1), handler);
        try {
            final long start = System.nanoTime();
            try {
                https.get("https://127.0.0.1:" + stalled.getLocalPort() + "/x", null, null).get(20, TimeUnit.SECONDS);
                org.junit.Assert.fail("expected the handshake to time out");
            } catch (java.util.concurrent.ExecutionException e) {
                org.junit.Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IOException);
            }
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            org.junit.Assert.assertTrue("took " + elapsedMs + " ms", elapsedMs < 5000);
            assertEquals(2, accepted.size());
        } finally {
            https.close();
            stalled.close();
            for (final java.net.Socket socket : accepted) {
                socket.close();
            }
        }
    }
}
