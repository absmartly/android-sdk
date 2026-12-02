package com.absmartly.android.sdk;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * What the SDK contributes to every app that uses it: the merged manifest, the minimum API level
 * and the consumer R8 rules, and the API levels its tests run on. Robolectric runs these tests on
 * the SDK's own merged manifest.
 */
@RunWith(RobolectricTestRunner.class)
public class PlatformContractTest {

    @Test
    public void manifestRequestsInternet() throws PackageManager.NameNotFoundException {
        final Context context = RuntimeEnvironment.getApplication();
        final PackageInfo info = context.getPackageManager()
                .getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS);
        assertNotNull("requested permissions", info.requestedPermissions);
        assertTrue(Arrays.toString(info.requestedPermissions),
                Arrays.asList(info.requestedPermissions).contains("android.permission.INTERNET"));
    }

    @Test
    public void minSdkIs24() {
        assertEquals(24, RuntimeEnvironment.getApplication().getApplicationInfo().minSdkVersion);
    }

    // robolectric.properties runs every Robolectric test on the minimum API level and on Android
    // 14, 15 and 16; dropping a level from it would otherwise go unnoticed.
    @Test
    public void robolectricRunsTheSupportedApiLevels() throws IOException {
        final Properties properties = new Properties();
        try (InputStream in = PlatformContractTest.class.getClassLoader()
                .getResourceAsStream("robolectric.properties")) {
            assertNotNull("robolectric.properties", in);
            properties.load(in);
        }
        assertEquals("24,34,35,36", properties.getProperty("sdk"));
    }

    // Without these, a minified app drops or renames the JSON model classes Jackson binds by
    // reflection, or fails R8 with "Missing class" for optional dependencies of Jackson, httpclient5
    // and slf4j-api that are not on Android. checkConsumerProguardRules checks that the release AAR
    // packages every rule of this file.
    @Test
    public void consumerRulesKeepModelsAndSilenceOptionalClasses() throws IOException {
        // Gradle runs unit tests from the module directory.
        final List<String> rules = new ArrayList<>();
        for (final String line : Files.readAllLines(new File("consumer-proguard-rules.pro").toPath(),
                StandardCharsets.UTF_8)) {
            rules.add(line.trim());
        }
        for (final String rule : new String[]{
                "-keepattributes *Annotation*",
                "-keep class com.absmartly.sdk.json.** { *; }",
                "-keep class com.fasterxml.jackson.** { *; }",
                "-dontwarn java.beans.ConstructorProperties",
                "-dontwarn java.beans.Transient",
                "-dontwarn org.conscrypt.Conscrypt",
                "-dontwarn org.ietf.jgss.**",
                "-dontwarn org.slf4j.impl.StaticLoggerBinder"}) {
            assertTrue(rule, rules.contains(rule));
        }
        // A multi-line rule: checked as a whole, so a missing brace fails too.
        final String keepAnnotatedMembers = "-keepclassmembers class * {\n"
                + "@com.fasterxml.jackson.annotation.* <fields>;\n"
                + "@com.fasterxml.jackson.annotation.* <methods>;\n"
                + "}";
        assertTrue(keepAnnotatedMembers, String.join("\n", rules).contains(keepAnnotatedMembers));
    }
}
