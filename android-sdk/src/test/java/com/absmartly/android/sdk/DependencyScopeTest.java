package com.absmartly.android.sdk;

import org.junit.Test;

import static org.junit.Assert.fail;

/**
 * What the SDK keeps off the runtime classpath it gives apps. The unit tests run on that
 * classpath. androidx.annotation would bring kotlin-stdlib 2.1, which apps on Kotlin below 2.0
 * cannot compile with; Apache HttpClient 5 would bring META-INF/DEPENDENCIES files that collide
 * when an app is packaged, and AndroidHTTPClient replaces it.
 */
public class DependencyScopeTest {

    @Test
    public void androidxAnnotationIsNotARuntimeDependency() {
        try {
            Class.forName("androidx.annotation.NonNull");
            fail("androidx.annotation is on the runtime classpath; declare it compileOnly");
        } catch (ClassNotFoundException expected) {
        }
    }

    @Test
    public void apacheHttpClientIsNotARuntimeDependency() {
        for (final String name : new String[]{
                "org.apache.hc.client5.http.impl.async.HttpAsyncClients",
                "org.apache.hc.client5.http.fluent.Request",
                "org.apache.hc.core5.http.HttpHost",
                "org.apache.hc.core5.http2.HttpVersionPolicy"}) {
            try {
                Class.forName(name);
                fail(name + " is on the runtime classpath; exclude Apache HttpClient 5 from core-api");
            } catch (ClassNotFoundException expected) {
            }
        }
    }
}
