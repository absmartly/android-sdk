package com.absmartly.android.sdk;

import org.junit.Test;

import static org.junit.Assert.fail;

/**
 * androidx.annotation is a compile-time dependency only. On the runtime classpath it would reach
 * every app together with kotlin-stdlib 2.1, which apps on Kotlin below 2.0 cannot compile with.
 * The unit tests run on the SDK's runtime classpath, so the annotations must not be on it.
 */
public class DependencyScopeTest {

    @Test
    public void androidxAnnotationIsNotARuntimeDependency() {
        try {
            Class.forName("androidx.annotation.NonNull");
            fail("androidx.annotation is on the runtime classpath; declare it compileOnly");
        } catch (ClassNotFoundException expected) {
            // compileOnly, as intended
        }
    }
}
