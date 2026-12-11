package com.absmartly.android.sdk;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.absmartly.sdk.DefaultHTTPClientConfig;
import com.absmartly.sdk.HTTPClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpRetryException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.ResponseCache;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLStreamHandler;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.Provider;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.HandshakeCompletedEvent;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * The SDK's default {@link HTTPClient}, on the platform {@link HttpURLConnection}. It follows
 * core-api's {@code DefaultHTTPClient}, which runs on Apache HttpClient 5, in what the SDK and the
 * collector see: the request line and query encoding, the headers and body core-api passes, the
 * retries of I/O failures and of 502/503 responses with DefaultHTTPClientRetryStrategy's delays,
 * redirects, the connect, TLS handshake and connection request timeouts, and the status code,
 * status message (Apache's standard English phrase), content type and content of the response.
 * Its exceptions are the platform's, not Apache's. The Apache libraries are not dependencies of
 * this SDK.
 *
 * <p>Other differences from Apache, all on the transport level:
 * <ul>
 *   <li>Requests ask for {@code Accept-Encoding: identity} (Apache sends no Accept-Encoding,
 *   which means the same), so that Android's connection does not ask for gzip. A caller's
 *   Accept-Encoding header is sent instead.</li>
 *   <li>User-Agent, Accept and connection management headers are the platform's, and the
 *   platform encodes header values and paths: non-ASCII bytes go out as UTF-8, where Apache sends
 *   ISO-8859-1. Android also removes "." and ".." segments from the path of the URL it is given;
 *   Apache sends them. Of two Content-Type headers a caller passes, the platform sends the last;
 *   Apache the first.</li>
 *   <li>The platform applies the app's cleartext policy to {@code http://} URLs on Android 9
 *   (API 28) and later; Apache does not consult it.</li>
 *   <li>On Android, requests ask for {@code Connection: close} and are not kept alive. Android's
 *   connection reads past {@code 100 Continue} only: it returns any other informational response,
 *   such as {@code 103 Early Hints}, as the response and pools the connection with the final
 *   response unread, where the next request would read it. On Android such a request fails with
 *   a {@link ProtocolException} and is not retried; Apache reads past it to the final response.
 *   The JDK's connection reads past it too, and keeps connections alive.</li>
 *   <li>When a connection drops after a GET was sent and before its response arrives, the
 *   platform may send the GET once more on a new connection before reporting the failure (the JDK
 *   always does; Android does when the connection was a reused one), and the retry loop counts
 *   that as one attempt. Apache does not resend on its own. A PUT or POST is never resent by the
 *   platform.</li>
 *   <li>Cancelling a returned future by the caller ends the request: a request waiting for a
 *   connection or for a retry is not sent, and one in progress is not sent again. core-api's
 *   {@code DefaultHTTPClient} does not pass the cancellation on to Apache, which completes the
 *   request. The SDK itself never cancels these futures.</li>
 *   <li>A final response whose Content-Type names an unsupported charset fails at once with that
 *   exception. Apache sends the request again up to the retry limit and then never completes
 *   it. As in Apache, the Content-Type of a response that is retried or redirected is not
 *   parsed.</li>
 *   <li>A URL whose scheme is not http or https fails with Apache's "Unroutable protocol scheme",
 *   also when it gives a port; Apache then sends the HTTP request to that port.</li>
 *   <li>A host name that is not a valid URI host (an underscore, say) is looked up only when it
 *   is printable ASCII without '@' or '%', and, in a redirect's Location, only when it has nothing
 *   but letters, digits, '-', '.', '_' and '~'. Others fail with an
 *   {@link java.net.UnknownHostException} without a lookup, because Android would map look-alike
 *   characters to another host. Apache looks them up, which only a hosts file could resolve.</li>
 *   <li>The platform consults the app-wide {@link java.net.CookieHandler} and
 *   {@link java.net.Authenticator}, which no connection can opt out of. With a CookieHandler
 *   installed, cookies a server sets are stored there and sent with later requests to that host;
 *   Apache keeps no cookies. With an Authenticator installed, a GET answered with a 401 or 407
 *   asking for credentials is sent again with the Authenticator's answer, about 20 times at most,
 *   after which the JDK returns the last response and Android fails the request. A PUT or POST
 *   is not sent again: the JDK returns the response, and Android fails the request with an
 *   {@link HttpRetryException}, which is not retried. Apache returns the first response.</li>
 * </ul>
 *
 * <p>Use it wherever core-api would create a {@code DefaultHTTPClient}, for example
 * {@code Client.create(clientConfig, AndroidHTTPClient.create())}.
 */
public final class AndroidHTTPClient implements HTTPClient {

    /** A client with {@link DefaultHTTPClientConfig}'s defaults. */
    @NonNull
    public static AndroidHTTPClient create() {
        return new AndroidHTTPClient(DefaultHTTPClientConfig.create(), null, null);
    }

    /**
     * A client configured like {@code DefaultHTTPClient.create(config)}. The connect timeout, the
     * connection request (lease) timeout, the retries, the retry interval and the security provider
     * apply. The keep-alive and the HTTP version policy do not: the platform manages connection
     * reuse and protocol negotiation for {@link HttpURLConnection}.
     *
     * @throws SecurityException if the TLS context cannot be created with the security provider
     * @throws IllegalArgumentException if a timeout is negative
     */
    @NonNull
    public static AndroidHTTPClient create(@NonNull DefaultHTTPClientConfig config) {
        return new AndroidHTTPClient(config, null, null);
    }

    // For tests: open connections with this handler instead of the platform default, for example
    // Android's own HTTP stack under Robolectric, whose default is the JDK's.
    @NonNull
    static AndroidHTTPClient create(@NonNull DefaultHTTPClientConfig config, @Nullable URLStreamHandler handler) {
        return new AndroidHTTPClient(config, handler, null);
    }

    // For tests: also use this TLS socket factory instead of the one built from the configuration.
    @NonNull
    static AndroidHTTPClient create(@NonNull DefaultHTTPClientConfig config, @Nullable URLStreamHandler handler,
            @Nullable SSLSocketFactory sslSocketFactory) {
        return new AndroidHTTPClient(config, handler, sslSocketFactory);
    }

    // Apache's pool limits and redirect cap, as DefaultHTTPClient configures them.
    static final int MAX_CONNECTIONS_TOTAL = 200;
    static final int MAX_CONNECTIONS_PER_ROUTE = 20;
    static final int MAX_REDIRECTS = 50;
    static final long CLOSE_GRACE_MS = 5000;
    private static final int MIN_RETRY_INTERVAL = 5;
    private static final String JSON_CONTENT_TYPE = "application/json; charset=UTF-8";
    private static final String FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=ISO-8859-1";

    // Apache's EnglishReasonPhraseCatalog. DefaultHTTPClient's responses carry this phrase for the
    // status code, not the one the server sent, and core-api reports it as the error message.
    private static final Map<Integer, String> REASON_PHRASES = new HashMap<>();

    static {
        REASON_PHRASES.put(100, "Continue");
        REASON_PHRASES.put(101, "Switching Protocols");
        REASON_PHRASES.put(102, "Processing");
        REASON_PHRASES.put(103, "Early Hints");
        REASON_PHRASES.put(200, "OK");
        REASON_PHRASES.put(201, "Created");
        REASON_PHRASES.put(202, "Accepted");
        REASON_PHRASES.put(203, "Non Authoritative Information");
        REASON_PHRASES.put(204, "No Content");
        REASON_PHRASES.put(205, "Reset Content");
        REASON_PHRASES.put(206, "Partial Content");
        REASON_PHRASES.put(207, "Multi-Status");
        REASON_PHRASES.put(208, "Already Reported");
        REASON_PHRASES.put(226, "IM Used");
        REASON_PHRASES.put(300, "Multiple Choices");
        REASON_PHRASES.put(301, "Moved Permanently");
        REASON_PHRASES.put(302, "Moved Temporarily");
        REASON_PHRASES.put(303, "See Other");
        REASON_PHRASES.put(304, "Not Modified");
        REASON_PHRASES.put(305, "Use Proxy");
        REASON_PHRASES.put(307, "Temporary Redirect");
        REASON_PHRASES.put(308, "Permanent Redirect");
        REASON_PHRASES.put(400, "Bad Request");
        REASON_PHRASES.put(401, "Unauthorized");
        REASON_PHRASES.put(402, "Payment Required");
        REASON_PHRASES.put(403, "Forbidden");
        REASON_PHRASES.put(404, "Not Found");
        REASON_PHRASES.put(405, "Method Not Allowed");
        REASON_PHRASES.put(406, "Not Acceptable");
        REASON_PHRASES.put(407, "Proxy Authentication Required");
        REASON_PHRASES.put(408, "Request Timeout");
        REASON_PHRASES.put(409, "Conflict");
        REASON_PHRASES.put(410, "Gone");
        REASON_PHRASES.put(411, "Length Required");
        REASON_PHRASES.put(412, "Precondition Failed");
        REASON_PHRASES.put(413, "Request Too Long");
        REASON_PHRASES.put(414, "Request-URI Too Long");
        REASON_PHRASES.put(415, "Unsupported Media Type");
        REASON_PHRASES.put(416, "Requested Range Not Satisfiable");
        REASON_PHRASES.put(417, "Expectation Failed");
        REASON_PHRASES.put(419, "Insufficient Space On Resource");
        REASON_PHRASES.put(420, "Method Failure");
        REASON_PHRASES.put(421, "Misdirected Request");
        REASON_PHRASES.put(422, "Unprocessable Entity");
        REASON_PHRASES.put(423, "Locked");
        REASON_PHRASES.put(424, "Failed Dependency");
        REASON_PHRASES.put(425, "Too Early");
        REASON_PHRASES.put(426, "Upgrade Required");
        REASON_PHRASES.put(428, "Precondition Required");
        REASON_PHRASES.put(429, "Too Many Requests");
        REASON_PHRASES.put(431, "Request Header Fields Too Large");
        REASON_PHRASES.put(451, "Unavailable For Legal Reasons");
        REASON_PHRASES.put(500, "Internal Server Error");
        REASON_PHRASES.put(501, "Not Implemented");
        REASON_PHRASES.put(502, "Bad Gateway");
        REASON_PHRASES.put(503, "Service Unavailable");
        REASON_PHRASES.put(504, "Gateway Timeout");
        REASON_PHRASES.put(505, "Http Version Not Supported");
        REASON_PHRASES.put(506, "Variant Also Negotiates");
        REASON_PHRASES.put(507, "Insufficient Storage");
        REASON_PHRASES.put(508, "Loop Detected");
        REASON_PHRASES.put(510, "Not Extended");
        REASON_PHRASES.put(511, "Network Authentication Required");
    }

    private final SSLSocketFactory sslSocketFactory;
    private final int connectTimeoutMs;
    private final long connectionRequestTimeoutMs;
    private final int maxRetries;
    private final long retryIntervalUs;
    // Runs the exchanges, one thread per leased connection. Application completion callbacks do
    // not run on these threads, the lease timer or the close thread.
    private final ThreadPoolExecutor executor;
    private final ExecutorService completionExecutor;
    // Ends lease waits and retry delays on time, and runs the forced close off the closing thread.
    private final ScheduledExecutorService scheduler;
    @Nullable
    private final URLStreamHandler handler;
    // How long close() waits for requests in progress; tests shorten it.
    long closeGraceMs = CLOSE_GRACE_MS;
    // For tests: runs in lease() before it takes leaseLock.
    @Nullable
    volatile Runnable beforeLeaseForTests;
    // Tests: runs on the exchange thread once a lease is granted, before the request is sent.
    @Nullable
    volatile Runnable beforeExchangeForTests;
    // Tests: runs as a request is completed, before the once-only check.
    @Nullable
    volatile Runnable beforeCompleteForTests;
    // Tests: runs the completions instead of the callback executor.
    @Nullable
    volatile Executor completionExecutorForTests;
    // Leased connections in total and per route, and the requests waiting for one in arrival
    // order, all guarded by leaseLock.
    private final java.util.concurrent.locks.ReentrantLock leaseLock = new java.util.concurrent.locks.ReentrantLock();
    private final Map<String, Integer> leases = new HashMap<>();
    private final LinkedList<Waiter> waiters = new LinkedList<>();
    private int totalLeases;
    // Requests not yet completed, which close() waits for and cancels; guarded by itself.
    private final Set<Call> calls = new HashSet<>();
    private volatile boolean closed;
    // Set by the forced close, which every request checks before it sends anything.
    private volatile boolean cancelled;

    private AndroidHTTPClient(@NonNull DefaultHTTPClientConfig config, @Nullable URLStreamHandler handler,
            @Nullable SSLSocketFactory sslSocketFactory) {
        this.handler = handler;
        this.connectTimeoutMs = (int) Math.min(Integer.MAX_VALUE,
                notNegative(config.getConnectTimeout(), "duration"));
        this.sslSocketFactory = sslSocketFactory != null ? sslSocketFactory : new HandshakeTimeoutSocketFactory(
                sslContext(config.getSecurityProvider()).getSocketFactory(), connectTimeoutMs);
        this.connectionRequestTimeoutMs = notNegative(config.getConnectionRequestTimeout(), "duration");
        this.maxRetries = config.getMaxRetries();
        this.retryIntervalUs = retryIntervalUs(config.getRetryInterval(), maxRetries);
        // A task is submitted only with a lease, so the threads running exchanges never outnumber
        // the leases; a thread that has just released its lease may still be finishing when the
        // lease is handed on, so the pool has no fixed maximum. Idle threads end after a minute.
        this.executor = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(), threads("absmartly-http-"));
        this.completionExecutor = Executors.newCachedThreadPool(threads("absmartly-http-callback-"));
        final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, threads("absmartly-http-timer-"));
        timers.setRemoveOnCancelPolicy(true);
        this.scheduler = timers;
    }

    private static ThreadFactory threads(final String prefix) {
        return new ThreadFactory() {
            private final AtomicInteger count = new AtomicInteger();

            @Override
            public Thread newThread(@NonNull Runnable runnable) {
                final Thread thread = new Thread(runnable, prefix + count.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    // As Apache's SSLContexts: TLS from the given provider, or the platform default.
    private static SSLContext sslContext(@Nullable Provider provider) {
        try {
            final SSLContext context = provider != null
                    ? SSLContext.getInstance("TLS", provider)
                    : SSLContext.getInstance("TLS");
            context.init(null, null, null);
            return context;
        } catch (Throwable e) {
            throw new SecurityException("Error initializing SSL context", e);
        }
    }

    private static long notNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative: " + value);
        }
        return value;
    }

    @Override
    public CompletableFuture<Response> get(@NonNull String url, @Nullable Map<String, String> query,
            @Nullable Map<String, String> headers) {
        return execute(new Request("GET", requestUri(url, query), headers, null));
    }

    @Override
    public CompletableFuture<Response> put(@NonNull String url, @Nullable Map<String, String> query,
            @Nullable Map<String, String> headers, @NonNull byte[] body) {
        return execute(entityRequest("PUT", url, query, headers, body));
    }

    @Override
    public CompletableFuture<Response> post(@NonNull String url, @Nullable Map<String, String> query,
            @Nullable Map<String, String> headers, @NonNull byte[] body) {
        return execute(entityRequest("POST", url, query, headers, body));
    }

    // Like Apache's SimpleRequestBuilder, a PUT or POST without a body sends its query parameters
    // as a form body instead of in the URL.
    private static Request entityRequest(String method, String url, @Nullable Map<String, String> query,
            @Nullable Map<String, String> headers, @Nullable byte[] body) {
        if (body == null && query != null && !query.isEmpty()) {
            final byte[] form = encodeQuery(query.entrySet(), StandardCharsets.ISO_8859_1, true)
                    .getBytes(StandardCharsets.US_ASCII);
            return new Request(method, requestUri(url, null), headers, new Body(form, FORM_CONTENT_TYPE));
        }
        return new Request(method, requestUri(url, query), headers,
                body != null ? new Body(body, JSON_CONTENT_TYPE) : null);
    }

    // The URI Apache requests: the parsed URL (a malformed one throws here, synchronously, as in
    // DefaultHTTPClient), "/" for an empty path, and the query parameters appended to any query it
    // already has, all percent-encoded as RFC 3986 unreserved characters.
    static URI requestUri(String url, @Nullable Map<String, String> query) {
        final URI uri = URI.create(url);
        String path = uri.getRawPath();
        if (path == null || path.trim().isEmpty()) {
            path = "/";
        }
        String rawQuery = uri.getRawQuery();
        if (query != null && !query.isEmpty()) {
            final List<Map.Entry<String, String>> parameters = new ArrayList<>();
            if (rawQuery != null) {
                parameters.addAll(parseQuery(rawQuery));
            }
            parameters.addAll(query.entrySet());
            rawQuery = encodeQuery(parameters, StandardCharsets.UTF_8, false);
        }
        final StringBuilder target = new StringBuilder();
        if (uri.getScheme() != null) {
            target.append(uri.getScheme()).append(':');
        }
        if (uri.getRawAuthority() != null) {
            target.append("//").append(uri.getRawAuthority());
        }
        target.append(path);
        if (rawQuery != null) {
            target.append('?').append(rawQuery);
        }
        return URI.create(target.toString());
    }

    private static List<Map.Entry<String, String>> parseQuery(String rawQuery) {
        final List<Map.Entry<String, String>> parameters = new ArrayList<>();
        for (final String pair : rawQuery.split("&")) {
            final int separator = pair.indexOf('=');
            final String name = separator >= 0 ? pair.substring(0, separator) : pair;
            if (!name.isEmpty()) {
                parameters.add(new AbstractMap.SimpleImmutableEntry<>(percentDecode(name),
                        separator >= 0 ? percentDecode(pair.substring(separator + 1)) : null));
            }
        }
        return parameters;
    }

    private static String percentDecode(String value) {
        try {
            // '+' stays a plus sign, as Apache parses a query (plusAsBlank false).
            return URLDecoder.decode(value.replace("+", "%2B"), "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return value;
        }
    }

    static String encodeQuery(Iterable<? extends Map.Entry<String, String>> parameters, Charset charset,
            boolean blankAsPlus) {
        final StringBuilder query = new StringBuilder();
        for (final Map.Entry<String, String> parameter : parameters) {
            if (query.length() > 0) {
                query.append('&');
            }
            percentEncode(query, parameter.getKey(), charset, blankAsPlus);
            if (parameter.getValue() != null) {
                query.append('=');
                percentEncode(query, parameter.getValue(), charset, blankAsPlus);
            }
        }
        return query.toString();
    }

    // Apache's PercentCodec with the RFC 3986 unreserved set: A-Z a-z 0-9 - . _ ~ stay, a blank
    // becomes '+' in a form body, and every other byte becomes %XX in upper case.
    private static void percentEncode(StringBuilder out, @Nullable String content, Charset charset,
            boolean blankAsPlus) {
        if (content == null) {
            return;
        }
        final ByteBuffer bytes = charset.encode(CharBuffer.wrap(content));
        while (bytes.hasRemaining()) {
            final int b = bytes.get() & 0xff;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '.' || b == '_' || b == '~') {
                out.append((char) b);
            } else if (blankAsPlus && b == ' ') {
                out.append('+');
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)))
                        .append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
    }

    private CompletableFuture<Response> execute(final Request request) {
        final Call call = new Call(request);
        synchronized (calls) {
            // Under the lock close() takes its snapshot with, so a request is either refused here
            // or seen by close().
            if (closed) {
                call.future.completeExceptionally(new CancellationException("Request execution cancelled"));
                return call.future;
            }
            calls.add(call);
        }
        // A future the caller cancels gives up its place in the lease queue or its retry wait at
        // once (core-api's DefaultHTTPClient does not pass a cancellation on to Apache).
        call.future.whenComplete(new java.util.function.BiConsumer<Response, Throwable>() {
            @Override
            public void accept(Response response, Throwable failure) {
                if (call.future.isCancelled()) {
                    call.abandon();
                }
            }
        });
        call.attempt();
        return call.future;
    }

    // One request through Apache's exec chain: AsyncRedirectExec around AsyncHttpRequestRetryExec,
    // with core-api's DefaultHTTPClientRetryStrategy.
    //
    // Redirects: a redirect with a Location is followed up to 50 times, never in a circle, keeping
    // the original request's method, headers and body, except that 301/302 (for POST) and 303 (for
    // other than GET/HEAD) turn it into a new GET without the original headers or body.
    //
    // Retries: an I/O failure, or a 502 or 503 response, is retried while the execution count,
    // shared by all attempts and redirects of the request, is at most maxRetries. A response that
    // is not valid HTTP fails at once, as Apache's ParseException does. A response retry waits
    // 5 ms plus an interval that doubles from retryInterval / 2^maxRetries; an I/O failure is
    // retried at once. Apache runs a retry from the start of the chain, so the redirect count and
    // the visited locations start over with the retried request.
    //
    // A request holds a thread only while it has a connection lease: waiting for a lease or for a
    // retry, it is a queued Waiter or a scheduled task.
    private final class Call {
        final CompletableFuture<Response> future = new CompletableFuture<>();
        // Set once by the first completion; a later one (a response racing the forced close) is
        // dropped, since the futures are completed asynchronously and in no guaranteed order.
        final AtomicBoolean completed = new AtomicBoolean();
        final Request original;
        // The state of the chain, touched by one thread at a time: each step hands it on.
        Request current;
        int execCount = 1;
        int redirectCount;
        final Set<URI> redirectLocations = new HashSet<>();
        // The connection of the exchange in progress, which the forced close disconnects; guarded
        // by this Call.
        @Nullable
        HttpURLConnection connection;
        // The retry wait in progress, which close() cancels; guarded by this Call.
        @Nullable
        ScheduledFuture<?> retry;

        Call(Request original) {
            this.original = original;
            this.current = original;
        }

        // The next attempt: lease a connection for the current request's route, then exchange.
        void attempt() {
            if (finished()) {
                return;
            }
            if (closed) {
                fail(new CancellationException("Request execution cancelled"));
                return;
            }
            final String route;
            try {
                route = route(current);
            } catch (Throwable e) {
                fail(e);
                return;
            }
            lease(route, this);
        }

        // Runs on an exchange thread once the lease for route is granted.
        void exchange(String route) {
            final Runnable hook = beforeExchangeForTests;
            if (hook != null) {
                hook.run();
            }
            if (finished()) {
                release(route);
                return;
            }
            Outcome outcome;
            try {
                try {
                    outcome = new Outcome(AndroidHTTPClient.this.exchange(current, this), null);
                } finally {
                    release(route);
                }
            } catch (Throwable e) {
                outcome = new Outcome(null, e);
            }
            next(outcome);
        }

        private void next(Outcome outcome) {
            if (finished()) {
                return;
            }
            try {
                if (outcome.failure != null) {
                    final Throwable e = outcome.failure;
                    if (e instanceof MalformedResponseException || e instanceof UnroutableException
                            || e instanceof InformationalResponseException || e instanceof HttpRetryException
                            || !(e instanceof IOException)
                            || closed || execCount > maxRetries) {
                        // Apache does not retry a response it cannot parse (a ParseException) or a
                        // request it cannot route (a ProtocolException). Android throws
                        // HttpRetryException when a response asks it to resend a streamed body,
                        // which Apache would have returned instead of sending the body again.
                        fail(e);
                        return;
                    }
                    execCount++;
                    restart();
                    attempt();
                    return;
                }
                final Exchange exchange = outcome.exchange;
                final int code = exchange.code;
                if ((code == 502 || code == 503) && execCount <= maxRetries) {
                    final long delayMs = retryDelayMs(execCount, retryIntervalUs);
                    execCount++;
                    restart();
                    scheduleRetry(delayMs);
                    return;
                }
                final String location = exchange.location;
                if (location == null || !isRedirect(code)) {
                    // Only the response returned to core gets its entity parsed.
                    complete(exchange.response(), null);
                    return;
                }
                if (redirectCount >= MAX_REDIRECTS) {
                    throw new ProtocolException("Maximum redirects (" + MAX_REDIRECTS + ") exceeded");
                }
                redirectCount++;
                final URI redirectUri = locationUri(current.uri, location);
                if (redirectLocations.contains(redirectUri)) {
                    throw new ProtocolException("Circular redirect to '" + redirectUri + "'");
                }
                redirectLocations.add(redirectUri);
                final Authority redirectAuthority = Authority.of(redirectUri);
                if (redirectAuthority == null || redirectAuthority.host.isEmpty()) {
                    throw new ProtocolException("Redirect URI does not specify a valid host name: " + redirectUri);
                }
                final boolean toGet = ((code == 301 || code == 302) && "POST".equals(current.method))
                        || (code == 303 && !"GET".equals(current.method) && !"HEAD".equals(current.method));
                current = toGet
                        ? new Request("GET", redirectUri, null, null)
                        : new Request(original.method, redirectUri, original.headers, current.body);
                attempt();
            } catch (Throwable e) {
                fail(e);
            }
        }

        // A retry sends the current request again, and its redirects start over.
        private void restart() {
            redirectCount = 0;
            redirectLocations.clear();
        }

        // A retry wait that close() ends at once, as Apache's close cancels a scheduled retry.
        private void scheduleRetry(long delayMs) {
            synchronized (this) {
                if (closed) {
                    fail(new CancellationException("Request execution cancelled"));
                    return;
                }
                try {
                    retry = scheduler.schedule(new Runnable() {
                        @Override
                        public void run() {
                            attempt();
                        }
                    }, delayMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    fail(new CancellationException("Request execution cancelled"));
                }
            }
        }

        // Complete the public future on a separate executor. CompletableFuture invokes dependent
        // callbacks synchronously on the completing thread, so this keeps application callbacks
        // off the lease timer, exchange workers and close().
        void complete(@Nullable final Response response, @Nullable final Throwable failure) {
            final Runnable hook = beforeCompleteForTests;
            if (hook != null) {
                hook.run();
            }
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            synchronized (calls) {
                calls.remove(this);
                calls.notifyAll();
            }
            final Executor forTests = completionExecutorForTests;
            try {
                (forTests != null ? forTests : completionExecutor).execute(new Runnable() {
                    @Override
                    public void run() {
                        if (failure == null) {
                            future.complete(response);
                        } else {
                            future.completeExceptionally(failure);
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                // The callback executor is shut down only after close() has completed every call.
                if (failure == null) {
                    future.complete(response);
                } else {
                    future.completeExceptionally(failure);
                }
            }
        }

        // Whether the call is over: completed, or its future cancelled by the caller, which ends
        // the call here rather than leaving it to hold close() until its grace period.
        boolean finished() {
            if (completed.get()) {
                return true;
            }
            if (future.isDone()) {
                complete(null, new CancellationException("Request execution cancelled"));
                return true;
            }
            return false;
        }

        void fail(Throwable e) {
            final Throwable failure = closed && !(e instanceof CancellationException)
                    ? new CancellationException("Request execution cancelled") : e;
            complete(null, failure);
        }

        // close(): a request waiting for a retry is not sent again.
        void cancelRetry() {
            final ScheduledFuture<?> pending;
            synchronized (this) {
                pending = retry;
            }
            if (pending != null && pending.cancel(false)) {
                fail(new CancellationException("Request execution cancelled"));
            }
        }

        // The caller cancelled the future: the request leaves the lease queue or its retry wait,
        // and ends.
        void abandon() {
            final ScheduledFuture<?> pending;
            synchronized (this) {
                pending = retry;
            }
            if (pending != null) {
                pending.cancel(false);
            }
            removeWaiter(this);
            finished();
        }

        // The forced close: the request fails at once. Returns its connection, for the caller to
        // close: disconnect() can wait for a read in progress.
        @Nullable
        HttpURLConnection cancel() {
            fail(new CancellationException("Request execution cancelled"));
            synchronized (this) {
                return connection;
            }
        }
    }

    private static final class Outcome {
        @Nullable
        final Exchange exchange;
        @Nullable
        final Throwable failure;

        Outcome(@Nullable Exchange exchange, @Nullable Throwable failure) {
            this.exchange = exchange;
            this.failure = failure;
        }
    }

    // DefaultHTTPClientRetryStrategy: retryIntervalUs = max(0, 2000 * (retryInterval - 5) /
    // 2^maxRetries), and the wait before attempt execCount + 1 is 5 + 2^(execCount - 1) *
    // retryIntervalUs / 1000 ms.
    static long retryIntervalUs(long retryIntervalMs, int maxRetries) {
        return Math.max(0, (2000 * (retryIntervalMs - MIN_RETRY_INTERVAL)) / (1L << maxRetries));
    }

    static long retryDelayMs(int execCount, long retryIntervalUs) {
        return MIN_RETRY_INTERVAL + (((1L << (execCount - 1)) * retryIntervalUs) / 1000);
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    // Apache's DefaultRedirectStrategy: the normalized Location with a lower-case host and "/" for
    // an empty path, rebuilt from the raw components, so that percent-encoded
    // characters stay encoded. A relative Location is resolved against the request URI, and its
    // syntax is then normalized as URIUtils.resolve does.
    static URI locationUri(URI requestUri, String location) throws ProtocolException {
        try {
            URI uri = new URI(location).normalize();
            final StringBuilder rebuilt = new StringBuilder();
            if (uri.getScheme() != null) {
                rebuilt.append(uri.getScheme()).append(':');
            }
            if (uri.getHost() != null) {
                rebuilt.append("//");
                if (uri.getRawUserInfo() != null) {
                    rebuilt.append(uri.getRawUserInfo()).append('@');
                }
                rebuilt.append(uri.getHost().toLowerCase(Locale.ROOT));
                if (uri.getPort() != -1) {
                    rebuilt.append(':').append(uri.getPort());
                }
            } else if (uri.getRawAuthority() != null) {
                // A host the URI parser does not accept, left to the name lookup as Apache does.
                final Authority authority = Authority.of(uri);
                rebuilt.append("//").append(authority != null ? authority.normalized() : uri.getRawAuthority());
            }
            final String path = uri.getRawPath();
            rebuilt.append(path == null || path.isEmpty() ? "/" : path);
            if (uri.getRawQuery() != null) {
                rebuilt.append('?').append(uri.getRawQuery());
            }
            if (uri.getRawFragment() != null) {
                rebuilt.append('#').append(uri.getRawFragment());
            }
            uri = new URI(rebuilt.toString());
            if (!uri.isAbsolute()) {
                uri = normalizeSyntax(requestUri.resolve(uri));
            }
            return uri;
        } catch (URISyntaxException | IllegalArgumentException e) {
            final ProtocolException exception = new ProtocolException("Invalid redirect URI: " + location);
            exception.initCause(e);
            throw exception;
        }
    }

    // An authority the URI parser rejects (a host with an underscore, say), split as Apache's
    // URIBuilder does: the user info up to the first '@', then the host up to the next ':', then a
    // port, which must be empty or parse as an int.
    private static final class Authority {
        @Nullable final String userInfo;
        final String host;
        final int port;

        private Authority(@Nullable String userInfo, String host, int port) {
            this.userInfo = userInfo;
            this.host = host;
            this.port = port;
        }

        // Null when the URI has no authority or its port is not a number: Apache finds no host.
        @Nullable
        static Authority of(URI uri) {
            if (uri.getHost() != null) {
                return new Authority(uri.getRawUserInfo(), uri.getHost(), uri.getPort());
            }
            String rest = uri.getRawAuthority();
            if (rest == null) {
                return null;
            }
            String userInfo = null;
            final int at = rest.indexOf('@');
            if (at >= 0) {
                userInfo = rest.substring(0, at);
                rest = rest.substring(at + 1);
            }
            final int colon = rest.indexOf(':');
            int port = -1;
            if (colon >= 0) {
                final String digits = rest.substring(colon + 1);
                if (!digits.isEmpty()) {
                    try {
                        port = Integer.parseInt(digits);
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
                rest = rest.substring(0, colon);
            }
            return new Authority(userInfo, rest, port);
        }

        // As Apache rebuilds it after normalizing: the host decoded, in lower case and encoded again,
        // so that a decoded ':' or '@' stays part of the host name.
        String normalized() {
            final StringBuilder out = new StringBuilder();
            if (userInfo != null) {
                out.append(userInfo).append('@');
            }
            percentEncode(out, percentDecode(host).toLowerCase(Locale.ROOT), StandardCharsets.UTF_8, false);
            if (port != -1) {
                out.append(':').append(port);
            }
            return out.toString();
        }
    }

    // URIBuilder.normalizeSyntax: a lower-case host; each path segment decoded and encoded again
    // with the unreserved set, without empty and dot segments (a trailing slash stays); each query
    // parameter decoded and encoded again, without parameters that have an empty name.
    private static URI normalizeSyntax(URI uri) throws URISyntaxException {
        final StringBuilder out = new StringBuilder(uri.getScheme()).append("://");
        if (uri.getHost() != null) {
            if (uri.getRawUserInfo() != null) {
                out.append(uri.getRawUserInfo()).append('@');
            }
            out.append(uri.getHost().toLowerCase(Locale.ROOT));
            if (uri.getPort() != -1) {
                out.append(':').append(uri.getPort());
            }
        } else {
            final Authority authority = Authority.of(uri);
            out.append(authority != null ? authority.normalized() : uri.getRawAuthority());
        }
        final String[] input = uri.getRawPath().split("/", -1);
        final List<String> segments = new ArrayList<>();
        for (final String raw : input) {
            final String segment = percentDecode(raw);
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
            } else {
                segments.add(segment);
            }
        }
        if (input[input.length - 1].isEmpty() || segments.isEmpty()) {
            segments.add("");
        }
        for (final String segment : segments) {
            out.append('/');
            percentEncode(out, segment, StandardCharsets.UTF_8, false);
        }
        if (uri.getRawQuery() != null) {
            final List<Map.Entry<String, String>> parameters = parseQuery(uri.getRawQuery());
            if (!parameters.isEmpty()) {
                out.append('?').append(encodeQuery(parameters, StandardCharsets.UTF_8, false));
            }
        }
        if (uri.getRawFragment() != null) {
            out.append('#').append(uri.getRawFragment());
        }
        return new URI(out.toString());
    }

    // Apache's RoutingSupport and DefaultRoutePlanner: the route of a request, or why it has none.
    private static String route(Request request) throws IOException {
        if (request.uri.getRawAuthority() == null) {
            throw new UnroutableException("Target host is not specified");
        }
        if (request.uri.getScheme() == null) {
            throw new UnroutableException("Protocol scheme is not specified");
        }
        final Authority authority = Authority.of(request.uri);
        if (authority == null) {
            throw new UnroutableException("Target host is not specified");
        }
        if (authority.host.isEmpty()) {
            // Apache's HttpHost rejects it.
            throw new IllegalArgumentException("Host name must not be empty");
        }
        final String scheme = request.uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            final String host = request.uri.getHost() != null ? request.uri.getHost() : authority.host;
            throw new UnroutableException("Unroutable protocol scheme: " + scheme + "://" + host);
        }
        if (request.uri.getHost() == null && !isPlainHostName(authority.host)) {
            // Apache looks the name up as it is, and no name with an '@', a '%' or a character
            // outside printable ASCII resolves. The platform would split the authority elsewhere,
            // or decode the name and map it to another host (Android maps fullwidth digits).
            throw new java.net.UnknownHostException(authority.host);
        }
        final int port = authority.port != -1 ? authority.port : ("https".equals(scheme) ? 443 : 80);
        return scheme + "://" + authority.host.toLowerCase(Locale.ROOT) + ":" + port;
    }

    private static boolean isPlainHostName(String host) {
        for (int i = 0; i < host.length(); i++) {
            final char c = host.charAt(i);
            if (c <= ' ' || c > '~' || c == '@' || c == '%') {
                return false;
            }
        }
        return true;
    }

    // For tests: the routes leased since the client was created.
    int routeCount() {
        leaseLock.lock();
        try {
            return leases.size();
        } finally {
            leaseLock.unlock();
        }
    }

    // For tests: the requests waiting for a connection.
    int waitingCount() {
        leaseLock.lock();
        try {
            return waiters.size();
        } finally {
            leaseLock.unlock();
        }
    }

    // For tests: queues a waiter on the http route of host whose deadline has passed and whose
    // timeout has not fired yet.
    void queueExpiredWaiterForTests(String host) {
        leaseLock.lock();
        try {
            waiters.add(new Waiter("http://" + host + ":80", null, System.nanoTime() - 1));
        } finally {
            leaseLock.unlock();
        }
    }

    // For tests: the connections leased now.
    int leasedCount() {
        leaseLock.lock();
        try {
            return totalLeases;
        } finally {
            leaseLock.unlock();
        }
    }

    // For tests: the threads the exchanges run on, idle ones included.
    int exchangeThreads() {
        return executor.getPoolSize();
    }

    private static final class Waiter {
        final String route;
        // Null only for a test waiter.
        @Nullable
        final Call call;
        // System.nanoTime() after which the waiter gives up; Long.MAX_VALUE without a timeout.
        final long deadline;
        // The task that ends the wait at the deadline; guarded by leaseLock.
        @Nullable
        ScheduledFuture<?> timeout;

        Waiter(String route, @Nullable Call call, long deadline) {
            this.route = route;
            this.call = call;
            this.deadline = deadline;
        }

        boolean expired() {
            return deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0;
        }

        // Under leaseLock.
        void stopTimeout() {
            if (timeout != null) {
                timeout.cancel(false);
            }
        }
    }

    // Apache's StrictConnPool: a pooled connection is leased for each execution once both the
    // total and the route limit have room. A request that must wait joins the pending requests,
    // which a release serves in arrival order, each one that has room; a waiting request takes
    // nothing from the total and holds no thread. It gives up after the connection request timeout
    // (none when it is 0); the failure is not retried.
    private void lease(String route, Call call) {
        final Waiter waiter;
        boolean refused = false;
        boolean abandoned = false;
        final Runnable hook = beforeLeaseForTests;
        if (hook != null) {
            hook.run();
        }
        // close() may have dropped the waiters since attempt() checked: refuse under the lock.
        leaseLock.lock();
        try {
            if (closed) {
                waiter = null;
                refused = true;
            } else if (call.future.isCancelled()) {
                // Cancelled since attempt() checked; abandon() takes this lock, so either it
                // removes the waiter queued here or the cancellation is seen here.
                waiter = null;
                abandoned = true;
            } else if (tryLease(route)) {
                waiter = null;
            } else {
                waiter = new Waiter(route, call, connectionRequestTimeoutMs == 0 ? Long.MAX_VALUE
                        : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectionRequestTimeoutMs));
                waiters.add(waiter);
            }
        } finally {
            leaseLock.unlock();
        }
        if (refused) {
            call.fail(new CancellationException("Request execution cancelled"));
            return;
        }
        if (abandoned) {
            call.finished();
            return;
        }
        if (waiter == null) {
            dispatch(route, call);
            return;
        }
        if (connectionRequestTimeoutMs == 0) {
            return;
        }
        boolean timeoutRejected = false;
        leaseLock.lock();
        try {
            // Not yet granted or dropped: arm the timeout.
            if (waiters.contains(waiter)) {
                try {
                    waiter.timeout = scheduler.schedule(new Runnable() {
                        @Override
                        public void run() {
                            timeOut(waiter);
                        }
                    }, connectionRequestTimeoutMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    // close() shut the scheduler down after it dropped the waiters.
                    waiters.remove(waiter);
                    timeoutRejected = true;
                }
            }
        } finally {
            leaseLock.unlock();
        }
        if (timeoutRejected) {
            call.fail(new CancellationException("Request execution cancelled"));
        }
    }

    private void timeOut(Waiter waiter) {
        leaseLock.lock();
        try {
            if (!waiters.remove(waiter)) {
                // Granted or dropped first.
                return;
            }
        } finally {
            leaseLock.unlock();
        }
        if (waiter.call != null) {
            waiter.call.fail(connectionRequestTimeout());
        }
    }

    private TimeoutException connectionRequestTimeout() {
        return new TimeoutException("Connection request timed out after " + connectionRequestTimeoutMs + " ms");
    }

    // Under leaseLock.
    private boolean tryLease(String route) {
        final Integer leased = leases.get(route);
        if (totalLeases >= MAX_CONNECTIONS_TOTAL || (leased != null && leased >= MAX_CONNECTIONS_PER_ROUTE)) {
            return false;
        }
        leases.put(route, leased == null ? 1 : leased + 1);
        totalLeases++;
        return true;
    }

    private void release(String route) {
        final List<Waiter> granted = new ArrayList<>();
        final List<Waiter> expired = new ArrayList<>();
        leaseLock.lock();
        try {
            leases.put(route, leases.get(route) - 1);
            totalLeases--;
            grantWaiters(granted, expired);
        } finally {
            leaseLock.unlock();
        }
        for (final Waiter waiter : expired) {
            if (waiter.call != null) {
                waiter.call.fail(connectionRequestTimeout());
            }
        }
        for (final Waiter waiter : granted) {
            if (waiter.call != null) {
                dispatch(waiter.route, waiter.call);
            } else {
                release(waiter.route);
            }
        }
    }

    // Under leaseLock. As Apache's processPendingRequests: the waiters in arrival order, each one
    // whose route has room now gets a connection, and a waiter past its deadline is dropped, not
    // granted, and times out.
    private void grantWaiters(List<Waiter> granted, List<Waiter> expired) {
        for (final java.util.Iterator<Waiter> pending = waiters.iterator(); pending.hasNext(); ) {
            if (totalLeases >= MAX_CONNECTIONS_TOTAL) {
                return;
            }
            final Waiter waiter = pending.next();
            if (waiter.expired()) {
                pending.remove();
                waiter.stopTimeout();
                expired.add(waiter);
            } else if (tryLease(waiter.route)) {
                pending.remove();
                waiter.stopTimeout();
                granted.add(waiter);
            }
        }
    }

    // Runs the exchange of a request that holds a lease for route. Only a shut-down executor
    // rejects it.
    private void dispatch(final String route, final Call call) {
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    call.exchange(route);
                }
            });
        } catch (RejectedExecutionException e) {
            // close() shut the executor down.
            release(route);
            call.fail(new CancellationException("Request execution cancelled"));
        }
    }

    // A request whose future the caller cancelled leaves the queue without a lease.
    private void removeWaiter(Call call) {
        leaseLock.lock();
        try {
            for (final java.util.Iterator<Waiter> pending = waiters.iterator(); pending.hasNext(); ) {
                final Waiter waiter = pending.next();
                if (waiter.call == call) {
                    pending.remove();
                    waiter.stopTimeout();
                }
            }
        } finally {
            leaseLock.unlock();
        }
    }

    // close(): the requests waiting for a connection are not sent.
    private void dropWaiters() {
        final List<Waiter> dropped;
        leaseLock.lock();
        try {
            dropped = new ArrayList<>(waiters);
            waiters.clear();
            for (final Waiter waiter : dropped) {
                waiter.stopTimeout();
            }
        } finally {
            leaseLock.unlock();
        }
        for (final Waiter waiter : dropped) {
            if (waiter.call != null) {
                waiter.call.fail(new CancellationException("Request execution cancelled"));
            }
        }
    }

    private Exchange exchange(Request request, Call call) throws IOException {
        final URL url = handler != null ? new URL(null, request.uri.toString(), handler) : request.uri.toURL();
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        synchronized (call) {
            // Under the lock the forced close takes the connection with, so a connection is either
            // refused here or disconnected by it.
            if (closed) {
                throw new CancellationException("Request execution cancelled");
            }
            call.connection = connection;
        }
        SSLSocketFactory tls = null;
        try {
            if (connection instanceof HttpsURLConnection) {
                tls = sslSocketFactory;
                ((HttpsURLConnection) connection).setSSLSocketFactory(tls);
            }
            connection.setRequestMethod(request.method);
            connection.setInstanceFollowRedirects(false);
            // Apache never answers from a cache. Caching is turned off only when the app installed a
            // ResponseCache, because with caching off the JDK adds Cache-Control and Pragma headers
            // Apache does not send.
            connection.setUseCaches(ResponseCache.getDefault() == null);
            connection.setConnectTimeout(connectTimeoutMs);
            // Apache sets no response timeout here.
            connection.setReadTimeout(0);
            boolean contentType = false;
            boolean acceptEncoding = false;
            if (request.headers != null) {
                for (final Map.Entry<String, String> header : request.headers.entrySet()) {
                    connection.setRequestProperty(header.getKey(), header.getValue());
                    contentType |= "Content-Type".equalsIgnoreCase(header.getKey());
                    acceptEncoding |= "Accept-Encoding".equalsIgnoreCase(header.getKey());
                }
            }
            if (!acceptEncoding) {
                // Apache asks for no content coding; without this, Android's HttpURLConnection
                // would ask for gzip.
                connection.setRequestProperty("Accept-Encoding", "identity");
            }
            if (isAndroidStack(connection)) {
                // Android's connection returns an informational response other than 100 Continue as
                // the response and pools the connection at once, with the final response unread, for
                // the next request to read as its own. Never let a caller's Connection header opt
                // back into that stale-response pool.
                connection.setRequestProperty("Connection", "close");
            }
            if (request.body != null) {
                if (!contentType) {
                    connection.setRequestProperty("Content-Type", request.body.contentType);
                }
                // Streamed with a fixed length: Apache sends a Content-Length, and the platform then
                // never resends the body on its own; only the retry loop here does.
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(request.body.content.length);
            }
            HandshakeTimeoutSocketFactory.LAYERED.remove();
            try {
                connection.connect();
            } finally {
                // The connection's handshake is done (or failed) when connect() returns. The JDK
                // runs handshake listeners on another thread, which can be late for the first read,
                // so the timeout is cleared here too.
                final Socket layered = HandshakeTimeoutSocketFactory.LAYERED.get();
                HandshakeTimeoutSocketFactory.LAYERED.remove();
                if (layered != null && !layered.isClosed()) {
                    layered.setSoTimeout(0);
                }
            }
            if (cancelled) {
                // Connected after the forced close disconnected what it could; nothing is sent.
                throw new CancellationException("Request execution cancelled");
            }
            if (request.body != null) {
                final OutputStream out = connection.getOutputStream();
                try {
                    out.write(request.body.content);
                } finally {
                    out.close();
                }
            }

            final int code;
            try {
                code = connection.getResponseCode();
            } catch (ProtocolException e) {
                // Android's connection rejects a status line it cannot parse.
                throw new MalformedResponseException(e.getMessage(), e);
            }
            if (code == -1) {
                throw new MalformedResponseException("Invalid HTTP response", null);
            }
            if (code >= 100 && code < 200) {
                // Android's connection reads past 100 Continue only. The final response after any
                // other informational one cannot be read, and sending the request again could
                // deliver a body the server already took, so the request fails and is not retried.
                throw new InformationalResponseException(code);
            }
            final String location = connection.getHeaderField("Location");
            // Apache gives a 204 or 304 response no entity: no content type and no content.
            final boolean hasEntity = code != 204 && code != 304;
            final byte[] content = hasEntity ? readBody(connection, code) : null;
            // Parsed only if this is the response returned, as Apache discards the entity of a
            // response it retries or redirects.
            final String contentTypeHeader = hasEntity ? connection.getHeaderField("Content-Type") : null;
            return new Exchange(code, location, contentTypeHeader, content);
        } finally {
            // A connection the JDK opened inside getResponseCode() to resend a GET may have set it.
            HandshakeTimeoutSocketFactory.LAYERED.remove();
            synchronized (call) {
                call.connection = null;
            }
            connection.disconnect();
        }
    }

    private static boolean isAndroidStack(HttpURLConnection connection) {
        return connection.getClass().getName().startsWith("com.android.okhttp.");
    }

    private static byte[] readBody(HttpURLConnection connection, int code) throws IOException {
        final InputStream in = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (in == null) {
            return new byte[0];
        }
        try {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            final byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                bytes.write(buffer, 0, read);
            }
            // A connection that closes before the declared length is an I/O failure for Apache;
            // the JDK's stream reports it as a normal end of the body.
            final long declared = connection.getContentLengthLong();
            if (declared >= 0 && bytes.size() < declared && connection.getHeaderField("Content-Encoding") == null) {
                throw new IOException("Premature end of Content-Length delimited message body (expected: "
                        + declared + "; received: " + bytes.size() + ")");
            }
            return bytes.toByteArray();
        } finally {
            in.close();
        }
    }

    // Apache's ContentType.parse: the MIME type before the first ';', as sent. A charset parameter
    // Charset.forName rejects fails the request with its exception.
    @Nullable
    static String mimeType(@Nullable String header) {
        if (header == null || header.trim().isEmpty()) {
            return null;
        }
        final String element = header.split(",", -1)[0];
        final String[] parts = element.split(";", -1);
        final String mimeType = parts[0].trim();
        if (mimeType.isEmpty()) {
            return null;
        }
        for (int i = 1; i < parts.length; ++i) {
            final int separator = parts[i].indexOf('=');
            if (separator < 0 || !"charset".equalsIgnoreCase(parts[i].substring(0, separator).trim())) {
                continue;
            }
            String charset = parts[i].substring(separator + 1).trim();
            if (charset.length() >= 2 && charset.startsWith("\"") && charset.endsWith("\"")) {
                charset = charset.substring(1, charset.length() - 1);
            }
            if (!charset.trim().isEmpty()) {
                Charset.forName(charset);
            }
            break;
        }
        return mimeType;
    }

    /**
     * Stops new requests, which then complete with a {@link CancellationException}, and waits up
     * to five seconds for requests in progress before cancelling them, as Apache's graceful close.
     * A request waiting for a connection or for a retry is cancelled at once. A request cancelled
     * after the five seconds completes with a {@link CancellationException} even if its response
     * arrives later; its connection is closed on another thread, so close() returns without
     * waiting for it. Futures are completed on a thread of their own, so close() does not run
     * their callbacks and can return before the callbacks of the requests it cancelled have run;
     * called from such a callback, it does not wait for that request.
     */
    @Override
    public void close() {
        final List<Call> pending;
        synchronized (calls) {
            closed = true;
            pending = new ArrayList<>(calls);
        }
        dropWaiters();
        for (final Call call : pending) {
            call.cancelRetry();
        }
        boolean done;
        try {
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeGraceMs);
            synchronized (calls) {
                while (!calls.isEmpty()) {
                    final long remainingNs = deadline - System.nanoTime();
                    if (remainingNs <= 0) {
                        break;
                    }
                    // Rounded up: wait(0) would wait forever.
                    calls.wait(TimeUnit.NANOSECONDS.toMillis(remainingNs) + 1);
                }
                done = calls.isEmpty();
            }
        } catch (InterruptedException e) {
            done = false;
            Thread.currentThread().interrupt();
        }
        if (!done) {
            cancelInProgress();
        }
        executor.shutdown();
        scheduler.shutdownNow();
        completionExecutor.shutdown();
    }

    // A blocked socket read ignores interrupts, so the connections are closed as well, and
    // disconnect() can wait for that read, so it runs on a thread of its own.
    private void cancelInProgress() {
        // Before the interrupts, so that a connect() they end early already sees it.
        cancelled = true;
        executor.shutdownNow();
        final List<Call> left;
        synchronized (calls) {
            left = new ArrayList<>(calls);
        }
        final List<HttpURLConnection> connections = new ArrayList<>();
        for (final Call call : left) {
            final HttpURLConnection connection = call.cancel();
            if (connection != null) {
                connections.add(connection);
            }
        }
        if (connections.isEmpty()) {
            return;
        }
        final Thread disconnect = new Thread(new Runnable() {
            @Override
            public void run() {
                for (final HttpURLConnection connection : connections) {
                    connection.disconnect();
                }
            }
        }, "absmartly-http-close");
        disconnect.setDaemon(true);
        disconnect.start();
    }

    // Bounds the TLS handshake by the connect timeout, as Apache's SSLIOSession does, without
    // changing how the platform sets up and verifies TLS. The platform connects a plain socket and
    // layers TLS over it through createSocket(socket, host, port, autoClose); the TLS socket gets
    // the connect timeout as its read timeout until its handshake completes, then none (Apache sets
    // no response timeout). exchange() clears it when connect() returns; a handshake listener
    // clears it for a connection the JDK opens inside getResponseCode() to resend a GET. The JDK
    // runs that listener on another thread and fixes a read's timeout when the read starts, so when
    // the listener runs late, the resent GET's response is read with the connect timeout and fails
    // if it is slower than that; the failure is retried like any I/O failure. Apache never resends
    // on its own. On Android the listener runs in the handshake. The handshake itself stays with
    // the platform, which configures the socket and checks the host name first. Unconnected
    // sockets are not supported, so the JDK also takes the layered path.
    static final class HandshakeTimeoutSocketFactory extends SSLSocketFactory {
        // The TLS socket the current thread's connect() layered, for exchange() to clear.
        static final ThreadLocal<Socket> LAYERED = new ThreadLocal<>();

        private final SSLSocketFactory delegate;
        private final int handshakeTimeoutMs;

        HandshakeTimeoutSocketFactory(SSLSocketFactory delegate, int handshakeTimeoutMs) {
            this.delegate = delegate;
            this.handshakeTimeoutMs = handshakeTimeoutMs;
        }

        private Socket bound(final Socket socket) throws IOException {
            socket.setSoTimeout(handshakeTimeoutMs);
            if (socket instanceof SSLSocket) {
                ((SSLSocket) socket).addHandshakeCompletedListener(new HandshakeCompletedListener() {
                    @Override
                    public void handshakeCompleted(HandshakeCompletedEvent event) {
                        try {
                            socket.setSoTimeout(0);
                        } catch (IOException ignored) {
                            // The socket is closed; the exchange fails on its own.
                        }
                    }
                });
            }
            LAYERED.set(socket);
            return socket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return bound(delegate.createSocket(socket, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return bound(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return bound(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return bound(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return bound(delegate.createSocket(address, port, localAddress, localPort));
        }
    }

    // A response that is not valid HTTP, which is not retried. On Android it also carries the
    // platform's other response protocol failures, such as too many authentication follow-ups,
    // which Apache would not retry either.
    private static final class MalformedResponseException extends ProtocolException {
        MalformedResponseException(String message, Throwable cause) {
            super(message);
            if (cause != null) {
                initCause(cause);
            }
        }
    }

    // An informational (1xx) response Android's connection returned as the response, with the final
    // response unread; not retried.
    private static final class InformationalResponseException extends ProtocolException {
        InformationalResponseException(int code) {
            super("Informational response " + code + " without a final response");
        }
    }

    // A request with no host or with a scheme other than http and https, which is not retried.
    private static final class UnroutableException extends ProtocolException {
        UnroutableException(String message) {
            super(message);
        }
    }

    private static final class Body {
        final byte[] content;
        final String contentType;

        Body(byte[] content, String contentType) {
            this.content = content;
            this.contentType = contentType;
        }
    }

    private static final class Request {
        final String method;
        final URI uri;
        final Map<String, String> headers;
        final Body body;

        Request(String method, URI uri, @Nullable Map<String, String> headers, @Nullable Body body) {
            this.method = method;
            this.uri = uri;
            this.headers = headers != null ? new LinkedHashMap<>(headers) : null;
            this.body = body;
        }
    }

    private static final class Exchange {
        final int code;
        @Nullable
        final String location;
        @Nullable
        final String contentType;
        @Nullable
        final byte[] content;

        Exchange(int code, @Nullable String location, @Nullable String contentType, @Nullable byte[] content) {
            this.code = code;
            this.location = location;
            this.contentType = contentType;
            this.content = content;
        }

        // A Content-Type with a charset Charset.forName rejects fails the request here.
        Response response() {
            return new DefaultResponse(code, REASON_PHRASES.get(code), mimeType(contentType), content);
        }
    }

    static final class DefaultResponse implements HTTPClient.Response {
        private final int statusCode;
        private final String statusMessage;
        private final String contentType;
        private final byte[] content;

        DefaultResponse(int statusCode, @Nullable String statusMessage, @Nullable String contentType,
                @Nullable byte[] content) {
            this.statusCode = statusCode;
            this.statusMessage = statusMessage;
            this.contentType = contentType;
            this.content = content;
        }

        @Override
        public int getStatusCode() {
            return statusCode;
        }

        @Override
        public String getStatusMessage() {
            return statusMessage;
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public byte[] getContent() {
            return content;
        }
    }
}
