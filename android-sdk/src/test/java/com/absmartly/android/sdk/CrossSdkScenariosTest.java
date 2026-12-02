package com.absmartly.android.sdk;

import android.content.Context;

import com.absmartly.sdk.ContextConfig;
import com.absmartly.sdk.ContextEventLogger;
import com.absmartly.sdk.DefaultContextDataDeserializer;
import com.absmartly.sdk.internal.SwitchbackAssigner;
import com.absmartly.sdk.json.ContextData;
import com.absmartly.sdk.json.Experiment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.ParameterizedRobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Replays the cross-SDK assignment-rule, semver, audience re-evaluation, system-attribute and
 * X-Agent scenarios (230-253 and 300-332 of absmartly/cross-sdk-tests), the holdout scenarios
 * (203-227) and the switchback scenarios (400-425) against ABSmartlyAndroid. The fixtures are
 * pinned copies; CI checks each against the upstream file at its recorded commit.
 *
 * The scenarios expect an exposure event from each step that queues one. Here the exposures are
 * collected in order and compared with what the context actually publishes at the end, which also
 * checks that the exposure flags, including ruleOverride, survive serialization. The data of each
 * logged exposure, goal and publish event, and the body of each explicit publish, is compared with
 * the scenario's expected data and, where the scenario gives one, with the shape of an earlier
 * step's event (sameShapeAs), as the cross-SDK test runner does.
 */
@RunWith(ParameterizedRobolectricTestRunner.class)
public class CrossSdkScenariosTest {
    private static final String[] RESOURCES = {
            "cross-sdk/assignment_rules_semver_scenarios.json",
            "cross-sdk/holdout_scenarios.json",
            "cross-sdk/switchback_scenarios.json",
    };
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Default client names for scenarios without a "client" object, as in the JavaScript wrapper.
    private static final String DEFAULT_APPLICATION = "test";
    private static final String DEFAULT_ENVIRONMENT = "test";

    // Scenario capabilities ABSmartlyAndroid cannot provide, with the reason. A scenario that requires
    // one of them is skipped, as the cross-SDK orchestrator does for an SDK that does not advertise it.
    static final Map<String, String> UNSUPPORTED = new HashMap<>();

    static {
        UNSUPPORTED.put("clientNoEnvironment", "ABSmartlyAndroid requires a non-empty environment, so there is"
                + " no client without one (scenarios 253 and 302)");
        UNSUPPORTED.put("clientAcceptsBlankApplication", "ABSmartlyAndroid rejects a blank application, so"
                + " there is no context to evaluate (scenario 323); scenario 322 covers the rejection");
    }

    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
    public static Collection<Object[]> scenarios() throws IOException {
        final List<Object[]> result = new ArrayList<>();
        for (final String resource : RESOURCES) {
            for (final JsonNode scenario : loadResource(resource).get("scenarios")) {
                result.add(new Object[]{scenario.get("name").asText(), scenario});
            }
        }
        return result;
    }

    static String unsupportedReason(JsonNode scenario) {
        for (final JsonNode capability : scenario.path("requires")) {
            final String reason = UNSUPPORTED.get(capability.asText());
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    private static JsonNode loadResource(String resource) throws IOException {
        try (InputStream in = CrossSdkScenariosTest.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("missing test resource " + resource);
            }
            return MAPPER.readTree(in);
        }
    }

    private final String name;
    private final JsonNode scenario;
    private RecordingHTTPClient http;
    private ABSmartlyAndroid sdk;
    private com.absmartly.sdk.Context context;
    private final List<JsonNode> expectedExposures = new ArrayList<>();
    private int exposuresExpectedAtLastPublish;
    private final BlockingQueue<LoggedEvent> loggedEvents = new LinkedBlockingQueue<>();
    // The events each step logged, by step index, for sameShapeAs.
    private final List<List<LoggedEvent>> stepEvents = new ArrayList<>();
    // The publish request bodies each step sent, by step index, for sameShapeAs.
    private final List<List<JsonNode>> stepPublishBodies = new ArrayList<>();
    private volatile ContextData readyData;
    private volatile ContextData refreshData;

    public CrossSdkScenariosTest(String name, JsonNode scenario) {
        this.name = name;
        this.scenario = scenario;
    }

    @Before
    public void setUp() {
        http = new RecordingHTTPClient();
    }

    @After
    public void tearDown() throws IOException {
        if (context != null && !context.isClosed()) {
            context.close();
        }
        if (sdk != null) {
            sdk.close();
        }
    }

    // Creates the SDK with the scenario's client names. Like the cross-SDK wrappers, only an omitted
    // name falls back to the default; any string, including "", is passed on unchanged.
    private void createSdk(JsonNode params) {
        final JsonNode client = params.path("client");
        final String application = client.has("application") ? client.get("application").asText()
                : DEFAULT_APPLICATION;
        final String environment = client.has("environment") ? client.get("environment").asText()
                : DEFAULT_ENVIRONMENT;
        final Context androidContext = RuntimeEnvironment.getApplication();
        sdk = new ABSmartlyAndroid("https://test.absmartly.io/v1", "key", application, environment, null,
                androidContext, () -> http);
    }

    @Test
    public void scenario() throws IOException, InterruptedException {
        final String unsupported = unsupportedReason(scenario);
        Assume.assumeTrue(name + ": " + unsupported, unsupported == null);

        int index = 0;
        for (final JsonNode step : scenario.get("steps")) {
            runStep(index++, step);
        }
        assertPublishedExposures();
    }

    private void runStep(int index, JsonNode step) throws IOException, InterruptedException {
        final String action = step.get("action").asText();
        final JsonNode params = step.get("params");
        final JsonNode expect = step.get("expect");
        final String where = name + " step " + index + " (" + action + ")";
        loggedEvents.clear();
        while (stepEvents.size() <= index) {
            stepEvents.add(Collections.<LoggedEvent>emptyList());
        }
        while (stepPublishBodies.size() <= index) {
            stepPublishBodies.add(Collections.<JsonNode>emptyList());
        }
        final int requestsBefore = http.requests("PUT").size();

        Object result = null;
        switch (action) {
            case "createContextWith":
            case "createContext":
                if (expect.has("status")) {
                    assertCreationRejected(where, params, expect);
                    return;
                }
                createSdk(params);
                if ("createContext".equals(action)) {
                    http.setContextData(MAPPER.writeValueAsString(scenario.get("contextData")));
                    context = sdk.createContext(contextConfig(params));
                    context.waitUntilReady();
                } else {
                    context = sdk.createContextWith(contextConfig(params), contextData(scenario.get("contextData")));
                }
                assertTrue(where, context.isReady());
                assertCreateResult(where, expect.get("result"));
                assertLoggedEvents(where, index, action, expect);
                for (final JsonNode event : expect.get("events")) {
                    // A ready event without data (scenarios 214-222) only counts.
                    if ("ready".equals(event.get("type").asText()) && event.has("data")) {
                        assertReadyExperiments(where, event.get("data").get("experiments"));
                    }
                }
                return;
            case "attribute":
                context.setAttribute(params.get("name").asText(), MAPPER.treeToValue(params.get("value"), Object.class));
                break;
            case "treatment":
                result = context.getTreatment(params.get("experimentName").asText());
                break;
            case "peek":
                result = context.peekTreatment(params.get("experimentName").asText());
                break;
            case "variableValue":
                result = context.getVariableValue(params.get("key").asText(),
                        MAPPER.treeToValue(params.get("defaultValue"), Object.class));
                break;
            case "peekVariableValue":
                result = context.peekVariableValue(params.get("key").asText(),
                        MAPPER.treeToValue(params.get("defaultValue"), Object.class));
                break;
            case "pending":
                result = context.getPendingCount();
                break;
            case "override":
                context.setOverride(params.get("experimentName").asText(), params.get("variant").asInt());
                break;
            case "customAssignment":
                context.setCustomAssignment(params.get("experimentName").asText(), params.get("variant").asInt());
                break;
            case "setUnit":
                context.setUnit(params.get("unitType").asText(), params.get("uid").asText());
                break;
            case "publish":
                context.publish();
                break;
            case "capturedRequests":
                assertCapturedRequests(where, params.get("method").asText(), expect);
                return;
            case "refresh":
                http.setContextData(MAPPER.writeValueAsString(params.get("newData")));
                context.refresh();
                break;
            // The switchback golden vectors (scenarios 400-405) call the core's assignment functions
            // directly, as the Java wrapper does: they have no context. The 64-bit values arrive as
            // decimal strings so that they are parsed exactly.
            case "switchbackAssign":
                assertEquals(where, expect.get("result"), MAPPER.valueToTree(SwitchbackAssigner.assign(
                        params.get("clusterUnit").asText(), Long.parseLong(params.get("periodIndex").asText()),
                        Long.parseLong(params.get("seed").asText()), params.get("armCount").asInt())));
                assertTrue(where + ": events", expect.get("events").isEmpty());
                return;
            case "switchbackPermutation":
                // The result is compared in order, which is what orderedResult asks for.
                assertEquals(where, expect.get("result"), MAPPER.valueToTree(SwitchbackAssigner.fisherYatesPermutation(
                        params.get("armCount").asInt(),
                        SwitchbackAssigner.baseHash(params.get("clusterUnit").asText(),
                                Long.parseLong(params.get("cycleIndex").asText()),
                                Long.parseLong(params.get("seed").asText())))));
                assertTrue(where + ": events", expect.get("events").isEmpty());
                return;
            default:
                fail(where + ": unsupported action");
        }

        // valueToTree(null) is null, not a NullNode.
        final JsonNode actual = result != null ? MAPPER.valueToTree(result) : NullNode.getInstance();
        assertEquals(where, expect.get("result"), actual);
        for (final JsonNode event : expect.get("events")) {
            if ("exposure".equals(event.get("type").asText())) {
                // An exposure without data (scenario 321) only counts.
                expectedExposures.add(event.has("data") ? event.get("data") : MAPPER.createObjectNode());
            }
        }
        assertLoggedEvents(where, index, action, expect);
        if ("publish".equals(action)) {
            assertPublishRequests(where, index, requestsBefore, expect);
        }
        for (final JsonNode event : expect.get("events")) {
            if ("refresh".equals(event.get("type").asText()) && event.has("data")) {
                assertEventExperiments(where + ": refresh event data", event.get("data").get("experiments"),
                        refreshData);
            }
        }
        if ("publish".equals(action)) {
            exposuresExpectedAtLastPublish = expectedExposures.size();
        }
        // Checked per step, so an exposure queued a step early (peekVariableValue exposing like
        // getVariableValue) fails here instead of being hidden by later deduplication.
        assertEquals(where + ": pending exposures", expectedExposures.size() - exposuresExpectedAtLastPublish,
                context.getPendingCount());
    }

    // The events the context logged during this step, in order. Core logs ready and refresh on the
    // HTTP thread after completing the future the step waited on, so each expected event may arrive a
    // little later, and on the steps that log off-thread a late extra one is waited for briefly rather
    // than left for the next step. Ready and refresh payloads are compared through the experiment
    // names; exposure, goal and publish payloads here.
    private void assertLoggedEvents(String where, int index, String action, JsonNode expect)
            throws InterruptedException {
        final List<String> expected = new ArrayList<>();
        final List<LoggedEvent> logged = new ArrayList<>();
        for (final JsonNode event : expect.get("events")) {
            expected.add(event.get("type").asText());
            final LoggedEvent next = loggedEvents.poll(5, TimeUnit.SECONDS);
            if (next != null) {
                logged.add(next);
            }
        }
        final boolean offThread = action.startsWith("createContext") || "refresh".equals(action)
                || "publish".equals(action);
        final LoggedEvent extra = offThread ? loggedEvents.poll(50, TimeUnit.MILLISECONDS) : loggedEvents.poll();
        if (extra != null) {
            logged.add(extra);
            loggedEvents.drainTo(logged);
        }
        final List<String> types = new ArrayList<>();
        for (final LoggedEvent event : logged) {
            types.add(event.type);
        }
        assertEquals(where + ": events", expected, types);
        stepEvents.set(index, logged);

        int i = 0;
        for (final JsonNode event : expect.get("events")) {
            final LoggedEvent actual = logged.get(i);
            final String at = where + ": events[" + i + "]";
            if (event.has("sameShapeAs")) {
                assertSameShape(at + " sameShapeAs step " + event.get("sameShapeAs").asInt(), actual.data,
                        referenceEvent(at, index, event.get("sameShapeAs").asInt(), i));
            }
            if (actual.data != null && event.has("data")) {
                assertDataMatches(at + ".data", event, actual.data);
            }
            ++i;
        }
    }

    // The event at the same position in an earlier step, as the cross-SDK runner resolves sameShapeAs.
    private JsonNode referenceEvent(String where, int index, int reference, int position) {
        assertTrue(where + ": sameShapeAs must name an earlier step", reference >= 0 && reference < index);
        final List<LoggedEvent> events = stepEvents.get(reference);
        assertTrue(where + ": step " + reference + " has no event " + position, position < events.size());
        final JsonNode data = events.get(position).data;
        assertTrue(where + ": step " + reference + " event " + position + " has no data", data != null);
        return data;
    }

    // Each explicit publish sends exactly one request, whose body matches the expected publish data.
    private void assertPublishRequests(String where, int index, int requestsBefore, JsonNode expect)
            throws IOException {
        final List<RecordingHTTPClient.Request> requests = http.requests("PUT");
        final List<JsonNode> published = new ArrayList<>();
        for (final JsonNode event : expect.get("events")) {
            if ("publish".equals(event.get("type").asText())) {
                published.add(event);
            }
        }
        assertEquals(where + ": publish requests", published.size(), requests.size() - requestsBefore);
        final List<JsonNode> bodies = new ArrayList<>();
        for (int i = 0; i < published.size(); ++i) {
            bodies.add(MAPPER.readTree(requests.get(requestsBefore + i).bodyString()));
        }
        stepPublishBodies.set(index, bodies);
        for (int i = 0; i < published.size(); ++i) {
            final JsonNode event = published.get(i);
            final String at = where + ": request body " + i;
            if (event.has("sameShapeAs")) {
                final int reference = event.get("sameShapeAs").asInt();
                assertSameShape(at + " sameShapeAs step " + reference, bodies.get(i),
                        referencePublishBody(at, index, reference, i));
            }
            if (event.has("data")) {
                assertDataMatches(at, event, bodies.get(i));
            }
        }
    }

    private JsonNode referencePublishBody(String where, int index, int reference, int position) {
        assertTrue(where + ": sameShapeAs must name an earlier step", reference >= 0 && reference < index);
        final List<JsonNode> bodies = stepPublishBodies.get(reference);
        assertTrue(where + ": step " + reference + " has no publish request " + position,
                position < bodies.size());
        return bodies.get(position);
    }

    // The expected data is a subset of the actual: every expected field must be present and equal,
    // numbers by value (1 equals 1.0). A publish's units are matched in any order when the scenario
    // sets unorderedUnits, because an SDK publishes them in its own map order.
    private static void assertDataMatches(String where, JsonNode expectedEvent, JsonNode actual) {
        final JsonNode expected = expectedEvent.get("data");
        if (!expected.isObject() || !actual.isObject()) {
            assertTrue(where + ": expected " + expected + " but was " + actual, matches(actual, expected));
            return;
        }
        final Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
        while (fields.hasNext()) {
            final Map.Entry<String, JsonNode> field = fields.next();
            final JsonNode value = actual.get(field.getKey());
            final boolean ok = "units".equals(field.getKey()) && expectedEvent.path("unorderedUnits").asBoolean(false)
                    ? matchesUnordered(value, field.getValue())
                    : matches(value, field.getValue());
            assertTrue(where + "." + field.getKey() + ": expected " + field.getValue() + " but was " + value, ok);
        }
    }

    static boolean matches(JsonNode actual, JsonNode expected) {
        if (actual == null || actual.isMissingNode()) {
            return false;
        }
        if (expected.isObject()) {
            if (!actual.isObject()) {
                return false;
            }
            final Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
            while (fields.hasNext()) {
                final Map.Entry<String, JsonNode> field = fields.next();
                if (!matches(actual.get(field.getKey()), field.getValue())) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (!actual.isArray() || actual.size() != expected.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); ++i) {
                if (!matches(actual.get(i), expected.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isNumber()) {
            return actual.isNumber() && actual.decimalValue().compareTo(expected.decimalValue()) == 0;
        }
        return expected.equals(actual);
    }

    // A one-to-one match in any order.
    static boolean matchesUnordered(JsonNode actual, JsonNode expected) {
        if (actual == null || !actual.isArray() || !expected.isArray() || actual.size() != expected.size()) {
            return false;
        }
        final List<JsonNode> remaining = new ArrayList<>();
        for (final JsonNode element : actual) {
            remaining.add(element);
        }
        for (final JsonNode element : expected) {
            boolean found = false;
            for (int i = 0; i < remaining.size(); ++i) {
                if (matches(remaining.get(i), element)) {
                    remaining.remove(i);
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    // Field names and array lengths only, recursively: values may differ (another experiment's id),
    // but an added or dropped field may not.
    static void assertSameShape(String where, JsonNode actual, JsonNode reference) {
        assertTrue(where + ": no event data", actual != null);
        if (reference.isObject()) {
            assertTrue(where + ": expected an object but was " + actual, actual.isObject());
            final List<String> referenceKeys = new ArrayList<>();
            reference.fieldNames().forEachRemaining(referenceKeys::add);
            final List<String> actualKeys = new ArrayList<>();
            actual.fieldNames().forEachRemaining(actualKeys::add);
            Collections.sort(referenceKeys);
            Collections.sort(actualKeys);
            assertEquals(where + " keys", referenceKeys, actualKeys);
            for (final String key : referenceKeys) {
                assertSameShape(where + "." + key, actual.get(key), reference.get(key));
            }
        } else if (reference.isArray()) {
            assertTrue(where + ": expected an array but was " + actual, actual.isArray());
            assertEquals(where + " length", reference.size(), actual.size());
            for (int i = 0; i < reference.size(); ++i) {
                assertSameShape(where + "[" + i + "]", actual.get(i), reference.get(i));
            }
        } else {
            assertTrue(where + ": expected a value but was " + actual, !actual.isContainerNode());
        }
    }

    // The SDK rejects the client configuration, so no context is created. The cross-SDK wrappers
    // report this as a 400 carrying the SDK's message; ABSmartlyAndroid throws IllegalArgumentException
    // with its own message ("application is required").
    private void assertCreationRejected(String where, JsonNode params, JsonNode expect) {
        assertEquals(where, 400, expect.get("status").asInt());
        try {
            createSdk(params);
            fail(where + ": expected the client configuration to be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(where, expected.getMessage().endsWith("is required"));
        }
    }

    private void assertCapturedRequests(String where, String method, JsonNode expect) {
        final List<RecordingHTTPClient.Request> requests = http.requests(method);
        assertTrue(where + ": requests", requests.size() >= expect.get("minRequests").asInt());
        final Iterator<Map.Entry<String, JsonNode>> patterns = expect.get("headerPatterns").fields();
        while (patterns.hasNext()) {
            final Map.Entry<String, JsonNode> pattern = patterns.next();
            final Pattern regex = Pattern.compile(pattern.getValue().asText().replace("{lang}", "android"));
            for (final RecordingHTTPClient.Request request : requests) {
                final String value = request.headers.get(pattern.getKey());
                assertTrue(where + ": " + pattern.getKey() + "=" + value, value != null && regex.matcher(value).matches());
            }
        }
    }

    private static final class LoggedEvent {
        final String type;
        final JsonNode data;

        LoggedEvent(String type, JsonNode data) {
            this.type = type;
            this.data = data;
        }
    }

    private ContextConfig contextConfig(JsonNode params) {
        final ContextConfig config = ContextConfig.create().setEventLogger(new ContextEventLogger() {
            @Override
            public void handleEvent(com.absmartly.sdk.Context context, EventType event, Object data) {
                JsonNode json = null;
                if (event == EventType.Ready) {
                    readyData = (ContextData) data;
                } else if (event == EventType.Refresh) {
                    refreshData = (ContextData) data;
                } else if (event == EventType.Exposure || event == EventType.Goal || event == EventType.Publish) {
                    // Serialized when logged, as the cross-SDK wrappers do, so later changes don't show.
                    json = MAPPER.valueToTree(data);
                }
                loggedEvents.add(new LoggedEvent(event.name().toLowerCase(Locale.ROOT), json));
            }
        });
        final Iterator<Map.Entry<String, JsonNode>> units = params.get("units").fields();
        while (units.hasNext()) {
            final Map.Entry<String, JsonNode> unit = units.next();
            config.setUnit(unit.getKey(), unit.getValue().asText());
        }
        final JsonNode options = params.get("options");
        if (options != null && options.has("publishDelay")) {
            config.setPublishDelay(options.get("publishDelay").asLong());
        }
        if (options != null && options.has("refreshPeriod")) {
            config.setRefreshInterval(options.get("refreshPeriod").asLong());
        }
        return config;
    }

    private static ContextData contextData(JsonNode json) throws IOException {
        final byte[] bytes = MAPPER.writeValueAsString(json).getBytes(StandardCharsets.UTF_8);
        return new DefaultContextDataDeserializer().deserialize(bytes, 0, bytes.length);
    }

    private void assertCreateResult(String where, JsonNode expected) {
        assertEquals(where, expected.get("ready").asBoolean(), context.isReady());
        assertEquals(where, expected.get("failed").asBoolean(), context.isFailed());
        assertEquals(where, expected.get("finalized").asBoolean(), context.isClosed());
    }

    private void assertReadyExperiments(String where, JsonNode expected) {
        final List<String> names = new ArrayList<>();
        for (final JsonNode experiment : expected) {
            names.add(experiment.get("name").asText());
        }
        final List<String> actual = new ArrayList<>();
        for (final String experiment : context.getExperiments()) {
            actual.add(experiment);
        }
        assertEquals(where, names, actual);
        assertEventExperiments(where + ": ready event data", expected, readyData);
    }

    private static void assertEventExperiments(String where, JsonNode expected, ContextData data) {
        final List<String> names = new ArrayList<>();
        for (final JsonNode experiment : expected) {
            names.add(experiment.get("name").asText());
        }
        final List<String> logged = new ArrayList<>();
        for (final Experiment experiment : data.experiments) {
            logged.add(experiment.name);
        }
        assertEquals(where, names, logged);
    }

    private void assertPublishedExposures() throws IOException {
        if (context == null) {
            assertTrue(name + ": exposures without a context", expectedExposures.isEmpty());
            return;
        }
        if (context.getPendingCount() > 0) {
            context.publish();
        }
        final List<JsonNode> published = new ArrayList<>();
        for (final RecordingHTTPClient.Request request : http.requests("PUT")) {
            final JsonNode exposures = MAPPER.readTree(request.bodyString()).get("exposures");
            if (exposures != null) {
                for (final JsonNode exposure : exposures) {
                    published.add(exposure);
                }
            }
        }

        assertEquals(name + ": published exposure count", expectedExposures.size(), published.size());
        for (int i = 0; i < expectedExposures.size(); ++i) {
            final JsonNode expected = expectedExposures.get(i);
            final JsonNode actual = published.get(i);
            final Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
            while (fields.hasNext()) {
                final Map.Entry<String, JsonNode> field = fields.next();
                assertEquals(name + ": exposure " + i + " " + field.getKey(), field.getValue(),
                        actual.get(field.getKey()));
            }
            // Scenarios recorded before ruleOverride existed leave it out; it must then be false.
            if (expected.size() > 0 && !expected.has("ruleOverride")) {
                assertEquals(name + ": exposure " + i + " ruleOverride", false,
                        actual.path("ruleOverride").asBoolean(false));
            }
        }
    }
}
