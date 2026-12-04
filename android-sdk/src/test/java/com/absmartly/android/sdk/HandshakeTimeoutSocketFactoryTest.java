package com.absmartly.android.sdk;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HandshakeCompletedEvent;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * AndroidHTTPClient.HandshakeTimeoutSocketFactory on its own, with a TLS socket whose handshake
 * listeners run late on another thread, as the JDK runs them. Robolectric replaces the JDK's TLS
 * provider with Conscrypt, which runs them in the handshake, so this runs without Robolectric.
 */
public class HandshakeTimeoutSocketFactoryTest {

    /**
     * An SSLSocket that records its read timeout and notifies listeners from a late thread, once the
     * test releases them.
     */
    static final class LateListenerSocket extends SSLSocket {
        final List<HandshakeCompletedListener> listeners = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch notified = new CountDownLatch(1);
        int soTimeout;

        @Override
        public synchronized void setSoTimeout(int timeout) {
            soTimeout = timeout;
            timeouts.add(timeout);
        }

        @Override
        public synchronized int getSoTimeout() {
            return soTimeout;
        }

        @Override
        public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {
            listeners.add(listener);
        }

        @Override
        public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {
            listeners.remove(listener);
        }

        @Override
        public void startHandshake() {
            final Thread late = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // The test always releases it, in a finally.
                        release.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    for (final HandshakeCompletedListener listener : listeners) {
                        listener.handshakeCompleted(new HandshakeCompletedEvent(LateListenerSocket.this, null));
                    }
                    notified.countDown();
                }
            });
            late.setDaemon(true);
            late.start();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return new String[0];
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
        }

        @Override
        public String[] getSupportedProtocols() {
            return new String[0];
        }

        @Override
        public String[] getEnabledProtocols() {
            return new String[0];
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
        }

        @Override
        public SSLSession getSession() {
            return null;
        }

        @Override
        public void setUseClientMode(boolean mode) {
        }

        @Override
        public boolean getUseClientMode() {
            return true;
        }

        @Override
        public void setNeedClientAuth(boolean need) {
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            throw new SocketException("not connected");
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            throw new SocketException("not connected");
        }
    }

    private static final class FixedFactory extends SSLSocketFactory {
        final LateListenerSocket socket = new LateListenerSocket();

        @Override
        public String[] getDefaultCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) {
            return socket;
        }

        @Override
        public Socket createSocket(String host, int port) {
            return socket;
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
            return socket;
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            return socket;
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) {
            return socket;
        }
    }

    @Test
    public void theLayeredSocketGetsTheConnectTimeoutAndIsHandedToTheConnection() throws IOException {
        final FixedFactory delegate = new FixedFactory();
        final AndroidHTTPClient.HandshakeTimeoutSocketFactory factory =
                new AndroidHTTPClient.HandshakeTimeoutSocketFactory(delegate, 700);
        AndroidHTTPClient.HandshakeTimeoutSocketFactory.LAYERED.remove();
        final Socket layered = factory.createSocket(new Socket(), "example.com", 443, true);
        assertEquals(700, layered.getSoTimeout());
        assertEquals(layered, AndroidHTTPClient.HandshakeTimeoutSocketFactory.LAYERED.get());
        AndroidHTTPClient.HandshakeTimeoutSocketFactory.LAYERED.remove();
    }

    // The connection's own read must not wait for the JDK's late listener: exchange() clears the
    // timeout as soon as connect() returns, and the listener clears it again later.
    @Test
    public void theTimeoutIsClearedWhenConnectReturnsNotOnlyByALateListener() throws Exception {
        final FixedFactory delegate = new FixedFactory();
        final AndroidHTTPClient.HandshakeTimeoutSocketFactory factory =
                new AndroidHTTPClient.HandshakeTimeoutSocketFactory(delegate, 700);
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(java.net.URL url) {
                return new javax.net.ssl.HttpsURLConnection(url) {
                    @Override
                    public void connect() throws IOException {
                        // As the platform does: layer TLS, handshake, return.
                        final SSLSocket socket = (SSLSocket) getSSLSocketFactory()
                                .createSocket(new Socket(), url.getHost(), 443, true);
                        socket.startHandshake();
                        // The listener has not run yet (it waits for the test on another thread).
                        assertEquals(700, socket.getSoTimeout());
                        connected = true;
                    }

                    @Override
                    public int getResponseCode() {
                        // The read starts here: the timeout must already be cleared.
                        assertEquals("the read would time out at the handshake timeout",
                                0, delegate.socket.getSoTimeout());
                        return 204;
                    }

                    @Override
                    public void disconnect() {
                    }

                    @Override
                    public boolean usingProxy() {
                        return false;
                    }

                    @Override
                    public String getCipherSuite() {
                        return null;
                    }

                    @Override
                    public java.security.cert.Certificate[] getLocalCertificates() {
                        return null;
                    }

                    @Override
                    public java.security.cert.Certificate[] getServerCertificates() {
                        return null;
                    }
                };
            }
        };
        final AndroidHTTPClient client = AndroidHTTPClient.create(
                com.absmartly.sdk.DefaultHTTPClientConfig.create().setMaxRetries(0), handler, factory);
        try {
            assertEquals(204, client.get("https://example.com/x", null, null).get(10, TimeUnit.SECONDS)
                    .getStatusCode());
        } finally {
            delegate.socket.release.countDown();
            client.close();
        }
        assertTrue(delegate.socket.notified.await(5, TimeUnit.SECONDS));
        assertEquals(0, delegate.socket.getSoTimeout());
    }

    // A connection the JDK opens inside getResponseCode() to resend a GET layers its TLS socket
    // after connect() returned; exchange() clears the hand-off when the request ends, so the next
    // request on the same pooled thread does not find that socket.
    @Test
    public void aSocketLayeredDuringTheResponseIsNotLeftOnThePooledThread() throws Exception {
        final FixedFactory delegate = new FixedFactory();
        final AndroidHTTPClient.HandshakeTimeoutSocketFactory factory =
                new AndroidHTTPClient.HandshakeTimeoutSocketFactory(delegate, 700);
        final List<Thread> threads = new ArrayList<>();
        final List<Object> leftOver = new ArrayList<>();
        final java.net.URLStreamHandler handler = new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(java.net.URL url) {
                // Opened before exchange() touches the hand-off, so this sees what the thread holds.
                synchronized (threads) {
                    threads.add(Thread.currentThread());
                    leftOver.add(AndroidHTTPClient.HandshakeTimeoutSocketFactory.LAYERED.get());
                }
                return new javax.net.ssl.HttpsURLConnection(url) {
                    @Override
                    public void connect() {
                        connected = true;
                    }

                    @Override
                    public int getResponseCode() throws IOException {
                        // The resend: a new TLS connection layered while the response is read.
                        getSSLSocketFactory().createSocket(new Socket(), url.getHost(), 443, true);
                        return 204;
                    }

                    @Override
                    public void disconnect() {
                    }

                    @Override
                    public boolean usingProxy() {
                        return false;
                    }

                    @Override
                    public String getCipherSuite() {
                        return null;
                    }

                    @Override
                    public java.security.cert.Certificate[] getLocalCertificates() {
                        return null;
                    }

                    @Override
                    public java.security.cert.Certificate[] getServerCertificates() {
                        return null;
                    }
                };
            }
        };
        final AndroidHTTPClient client = AndroidHTTPClient.create(
                com.absmartly.sdk.DefaultHTTPClientConfig.create().setMaxRetries(0), handler, factory);
        try {
            // Sequential requests: the cached pool hands each one to the thread the previous one
            // ran on once that thread is idle again; retry until it has.
            boolean reused = false;
            for (int i = 0; i < 50 && !reused; i++) {
                assertEquals(204, client.get("https://example.com/x", null, null).get(10, TimeUnit.SECONDS)
                        .getStatusCode());
                synchronized (threads) {
                    final int n = threads.size();
                    reused = n >= 2 && threads.get(n - 1) == threads.get(n - 2);
                }
                Thread.sleep(20);
            }
            assertTrue("no request ran on a reused pooled thread", reused);
            synchronized (threads) {
                for (final Object socket : leftOver) {
                    assertEquals("a pooled thread kept the previous request's layered socket", null, socket);
                }
            }
        } finally {
            client.close();
        }
    }
}
