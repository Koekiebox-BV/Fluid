/*
 * Koekiebox CONFIDENTIAL
 *
 * [2012] - [2017] Koekiebox (Pty) Ltd
 * All Rights Reserved.
 *
 * NOTICE: All information contained herein is, and remains the property
 * of Koekiebox and its suppliers, if any. The intellectual and
 * technical concepts contained herein are proprietary to Koekiebox
 * and its suppliers and may be covered by South African and Foreign Patents,
 * patents in process, and are protected by trade secret or copyright law.
 * Dissemination of this information or reproduction of this material is strictly
 * forbidden unless prior written permission is obtained from Koekiebox.
 */

package com.fluidbpm.ws.client.v1.config;

import com.fluidbpm.program.api.vo.config.Configuration;
import com.fluidbpm.program.api.vo.field.Field;
import com.fluidbpm.program.api.vo.flow.Flow;
import com.fluidbpm.program.api.vo.flow.FlowStep;
import com.fluidbpm.program.api.vo.form.Form;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibrary;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibraryTaskIdentifier;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibraryTaskIdentifier.ThirdPartyLibraryTaskType;
import com.fluidbpm.program.api.vo.ws.WS;
import com.fluidbpm.ws.client.FluidClientException;
import com.fluidbpm.ws.client.v1.ABaseClientWS;
import com.fluidbpm.ws.client.v1.ABaseTestCase;
import com.fluidbpm.ws.client.v1.flow.FlowClient;
import com.fluidbpm.ws.client.v1.flow.FlowStepClient;
import com.fluidbpm.ws.client.v1.form.FormDefinitionClient;
import com.fluidbpm.ws.client.v1.form.FormFieldClient;
import com.fluidbpm.ws.client.v1.user.LoginClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Exercises the deployed server and database, using an HTTP fixture only for runner discovery.
 * Enable with -Dfluid.test.runner.update.enabled=true against a disposable database with no
 * registered third-party actions. The Fluid server must be able to reach this JVM on loopback.
 */
public class TestThirdPartyLibraryUpdateIntegration extends ABaseTestCase {
    private static final String RUNNER_URL = "ExternalRunnerURL";

    @Before
    public void requireDisposableDatabaseTest() {
        Assume.assumeTrue("Requires an explicitly enabled disposable Fluid database",
                Boolean.getBoolean("fluid.test.runner.update.enabled"));
    }

    @Test(timeout = 180000)
    public void refreshRegistersAllTypesAndPreservesStateAcrossReplayAndRejectedUpdates() throws Exception {
        boolean originalTestMode = ABaseClientWS.IS_IN_JUNIT_TEST_MODE;
        ABaseClientWS.IS_IN_JUNIT_TEST_MODE = true;
        try (LoginClient login = new LoginClient(BASE_URL)) {
            String ticket = login.login(USERNAME, PASSWORD).getServiceTicket();
            try (ConfigurationClient config = new ConfigurationClient(BASE_URL, ticket);
                 FlowClient flows = new FlowClient(BASE_URL, ticket);
                 FlowStepClient steps = new FlowStepClient(BASE_URL, ticket);
                 FormDefinitionClient forms = new FormDefinitionClient(BASE_URL, ticket);
                 FormFieldClient fields = new FormFieldClient(BASE_URL, ticket);
                 RunnerFixture runner = new RunnerFixture()) {
                assertTrue("Runner update integration requires an empty third-party action registry",
                        identifiers(config).isEmpty());
                String prefix = "Runner update " + UUID.randomUUID();
                try (OwnedResources owned = new OwnedResources(config, flows, forms, fields, prefix)) {
                    owned.configureRunner(runner.url());
                    owned.createForm(prefix + " form");
                    owned.flow = flows.createFlow(new Flow(prefix + " flow", "Disposable runner update integration flow"));
                    FlowStep seed = new FlowStep("Seed runner", "Create the disposable external runner", owned.flow);
                    seed.setFlowStepType(FlowStep.StepType.JAVA_PROGRAM);
                    seed.setStepProperty(FlowStep.StepProperty.PropName.TaskIdentifier, owned.seedName);
                    seed.setStepProperty(FlowStep.StepProperty.PropName.AutoCreateCustomRunnerType,
                            ThirdPartyLibrary.CustomRunnerType.EXTERNAL);
                    owned.seedAttempted = true;
                    steps.createFlowStep(seed);
                    ThirdPartyLibraryTaskIdentifier initial = byName(config).get(owned.seedName);
                    assertNotNull("Workflow migration must create the seed runner identifier", initial);
                    owned.libraryId = initial.getThirdPartyLibraryId();
                    assertNotNull(owned.libraryId);
                    Long seedId = initial.getId();

                    Map<String, ThirdPartyLibraryTaskType> expected = expectedActions(prefix);
                    List<JsonObject> actions = manifestActions(expected, owned.form.getFormType());
                    // The seed is deliberately omitted: refresh must retain referenced registrations.
                    runner.setActions(actions);
                    refresh(config);
                    assertTrue("Refresh must discover the live runner manifest", runner.reads.get() > 0);
                    Map<String, Long> firstIds = assertRegistrations(config, owned, expected, seedId);

                    refresh(config);
                    assertEquals("Repeated refresh must retain IDs and avoid duplicates", firstIds,
                            assertRegistrations(config, owned, expected, seedId));

                    List<JsonObject> unknown = new ArrayList<>(actions);
                    unknown.add(action(prefix + " unknown", "Unknown Action", null));
                    runner.setActions(unknown);
                    assertValidationFailure(config);
                    assertEquals(firstIds, assertRegistrations(config, owned, expected, seedId));

                    runner.setActions(Collections.emptyList());
                    assertValidationFailure(config);
                    assertEquals(firstIds, assertRegistrations(config, owned, expected, seedId));

                    List<JsonObject> conflict = new ArrayList<>();
                    conflict.add(action(prefix + " rolled back", "Custom Program", null));
                    conflict.add(action(prefix + " CustomProgram", "Custom Scheduled Action", null));
                    runner.setActions(conflict);
                    assertValidationFailure(config);
                    assertEquals("A failed refresh must roll back earlier identifier inserts", firstIds,
                            assertRegistrations(config, owned, expected, seedId));

                    runner.setActions(actions);
                    refresh(config);
                    assertEquals(firstIds, assertRegistrations(config, owned, expected, seedId));
                }
                assertTrue("Fixture cleanup must remove all owned registrations", identifiers(config).isEmpty());
            }
        } finally {
            ABaseClientWS.IS_IN_JUNIT_TEST_MODE = originalTestMode;
        }
    }

    private static Map<String, ThirdPartyLibraryTaskType> expectedActions(String prefix) {
        Map<String, ThirdPartyLibraryTaskType> result = new LinkedHashMap<>();
        result.put(prefix + " CustomProgram", ThirdPartyLibraryTaskType.CustomProgram);
        result.put(prefix + " CustomWebAction", ThirdPartyLibraryTaskType.CustomWebAction);
        result.put(prefix + " CustomScheduledAction", ThirdPartyLibraryTaskType.CustomScheduledAction);
        result.put(prefix + " CalculatedFieldAction", ThirdPartyLibraryTaskType.CalculatedFieldAction);
        result.put(prefix + " CustomViewFilter", ThirdPartyLibraryTaskType.CustomViewFilter);
        return result;
    }

    private static List<JsonObject> manifestActions(Map<String, ThirdPartyLibraryTaskType> expected, String form) {
        Map<ThirdPartyLibraryTaskType, String> aliases = new LinkedHashMap<>();
        aliases.put(ThirdPartyLibraryTaskType.CustomProgram, "Custom Program");
        aliases.put(ThirdPartyLibraryTaskType.CustomWebAction, "Custom Web Action");
        aliases.put(ThirdPartyLibraryTaskType.CustomScheduledAction, "Custom Scheduled Action");
        aliases.put(ThirdPartyLibraryTaskType.CalculatedFieldAction, "Calculated Field Action");
        aliases.put(ThirdPartyLibraryTaskType.CustomViewFilter, "Custom View Filter");
        List<JsonObject> actions = new ArrayList<>();
        expected.forEach((name, type) -> actions.add(action(name, aliases.get(type),
                type == ThirdPartyLibraryTaskType.CustomWebAction ? form : null)));
        return actions;
    }

    private static JsonObject action(String name, String type, String form) {
        JsonObject action = new JsonObject();
        action.addProperty("actionIdentifier", name);
        action.addProperty("actionType", type);
        action.addProperty("actionLocation", "fixture.RunnerAction");
        if (form != null) {
            JsonArray forms = new JsonArray();
            forms.add(form);
            action.add("formDefinitions", forms);
        }
        return action;
    }

    private static void refresh(ConfigurationClient config) {
        ThirdPartyLibrary request = new ThirdPartyLibrary();
        request.setDescription("Disposable runner update integration fixture");
        config.upsertThirdPartyLibrary(request, true);
    }

    private static void assertValidationFailure(ConfigurationClient config) {
        try {
            refresh(config);
            fail("Expected runner configuration validation to fail");
        } catch (FluidClientException expected) {
            assertEquals(FluidClientException.ErrorCode.FIELD_VALIDATE, expected.getErrorCode());
        }
    }

    private static Map<String, Long> assertRegistrations(ConfigurationClient config, OwnedResources owned,
            Map<String, ThirdPartyLibraryTaskType> expected, Long seedId) {
        Map<String, ThirdPartyLibraryTaskIdentifier> actual = byName(config);
        assertEquals("Refresh must not omit or duplicate registrations", expected.size() + 1, actual.size());
        Map<String, Long> ids = new LinkedHashMap<>();
        for (Map.Entry<String, ThirdPartyLibraryTaskIdentifier> entry : actual.entrySet()) {
            String name = entry.getKey();
            ThirdPartyLibraryTaskIdentifier identifier = entry.getValue();
            assertNotNull("Persisted task ID for " + name, identifier.getId());
            assertEquals("Owning runner for " + name, owned.libraryId, identifier.getThirdPartyLibraryId());
            ids.put(name, identifier.getId());
            ThirdPartyLibraryTaskType type = expected.get(name);
            if (owned.seedName.equals(name)) {
                assertEquals(seedId, identifier.getId());
                type = ThirdPartyLibraryTaskType.CustomProgram;
            }
            assertNotNull("Unexpected identifier: " + name, type);
            assertEquals("Registered action type for " + name, type, identifier.getThirdPartyLibraryTaskType());
            List<Form> mappings = identifier.getFormDefinitions();
            if (type == ThirdPartyLibraryTaskType.CustomWebAction) {
                assertNotNull(mappings);
                assertEquals("Web Action form mapping must be unique", 1, mappings.size());
                assertEquals(owned.form.getFormType(), mappings.get(0).getFormType());
            } else {
                assertTrue("Only Web Actions have form mappings", mappings == null || mappings.isEmpty());
            }
        }
        return ids;
    }

    private static List<ThirdPartyLibraryTaskIdentifier> identifiers(ConfigurationClient config) {
        try {
            List<ThirdPartyLibraryTaskIdentifier> result = config.getAllThirdPartyTaskIdentifiers();
            return result == null ? Collections.emptyList() : result;
        } catch (FluidClientException error) {
            if (error.getErrorCode() == FluidClientException.ErrorCode.NO_RESULT) return Collections.emptyList();
            throw error;
        }
    }

    private static Map<String, ThirdPartyLibraryTaskIdentifier> byName(ConfigurationClient config) {
        Map<String, ThirdPartyLibraryTaskIdentifier> result = new LinkedHashMap<>();
        for (ThirdPartyLibraryTaskIdentifier identifier : identifiers(config)) {
            assertNull("Duplicate identifier: " + identifier.getTaskIdentifier(),
                    result.put(identifier.getTaskIdentifier(), identifier));
        }
        return result;
    }

    static final class OwnedResources implements AutoCloseable {
        final ConfigurationClient config;
        final FlowClient flows;
        final FormDefinitionClient forms;
        final FormFieldClient fields;
        final String seedName;
        String oldRunnerUrl;
        boolean runnerUrlChanged;
        boolean seedAttempted;
        Form form;
        Field field;
        Flow flow;
        Long libraryId;

        OwnedResources(ConfigurationClient config, FlowClient flows, FormDefinitionClient forms,
                FormFieldClient fields, String prefix) {
            this.config = config;
            this.flows = flows;
            this.forms = forms;
            this.fields = fields;
            this.seedName = prefix + " seed";
        }

        void createForm(String name) {
            Field field = new Field(name.replace("-", "") + " field");
            field.setFieldDescription("Disposable runner update integration field");
            this.field = this.fields.createFieldTextPlain(field);

            Form form = new Form(name);
            form.setFormDescription("Disposable runner update integration form");
            form.setFormFields(Collections.singletonList(this.field));
            this.form = this.forms.createFormDefinition(form);
        }

        void configureRunner(String url) {
            try {
                Configuration previous = this.config.getConfigurationByKey(RUNNER_URL);
                this.oldRunnerUrl = previous.getValue();
            } catch (FluidClientException error) {
                if (error.getErrorCode() != FluidClientException.ErrorCode.NO_RESULT) throw error;
                this.oldRunnerUrl = "";
            }
            this.runnerUrlChanged = true;
            this.config.upsertConfiguration(RUNNER_URL, url);
        }

        @Override
        public void close() throws Exception {
            Throwable failure = null;
            if (this.libraryId == null && this.seedAttempted) {
                failure = cleanup(failure, () -> {
                    ThirdPartyLibraryTaskIdentifier seed = byName(this.config).get(this.seedName);
                    if (seed != null) this.libraryId = seed.getThirdPartyLibraryId();
                });
            }
            if (this.flow != null) failure = cleanup(failure, () -> this.flows.deleteFlow(this.flow));
            if (this.libraryId != null) failure = cleanup(failure,
                    () -> this.config.deleteThirdPartyLibrary(new ThirdPartyLibrary(this.libraryId)));
            if (this.form != null) failure = cleanup(failure, () -> this.forms.deleteFormDefinition(this.form));
            if (this.field != null) failure = cleanup(failure, () -> this.fields.deleteField(this.field));
            if (this.runnerUrlChanged) failure = cleanup(failure,
                    () -> this.config.upsertConfiguration(RUNNER_URL, this.oldRunnerUrl));
            if (failure instanceof Exception) throw (Exception) failure;
            if (failure instanceof Error) throw (Error) failure;
        }

        private static Throwable cleanup(Throwable failure, Runnable action) {
            try {
                action.run();
            } catch (Throwable error) {
                if (failure == null) return error;
                failure.addSuppressed(error);
            }
            return failure;
        }
    }

    private static final class RunnerFixture implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger reads = new AtomicInteger();
        volatile String manifest;

        RunnerFixture() throws IOException {
            this.setActions(Collections.emptyList());
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext(path(WS.Path.CustomRunnerDestinationConfig.Version1.getEnvironmentConfig()), exchange -> {
                this.reads.incrementAndGet();
                this.respond(exchange);
            });
            this.server.createContext(path(WS.Path.CustomRunnerDestinationConfig.Version1.lockEnvironmentConfig()), this::respond);
            this.server.start();
        }

        String url() {
            return "http://127.0.0.1:" + this.server.getAddress().getPort() + "/";
        }

        void setActions(List<JsonObject> actions) {
            JsonObject config = new JsonObject();
            config.addProperty("fluidAPIVersion", "runner-update-integration");
            config.addProperty("timestamp", System.currentTimeMillis());
            config.addProperty("secretInstanceUUID", "runner-update-integration-instance");
            JsonArray array = new JsonArray();
            actions.forEach(array::add);
            config.add("customRunnerActions", array);
            this.manifest = config.toString();
        }

        private void respond(HttpExchange exchange) throws IOException {
            try {
                byte[] buffer = new byte[4096];
                while (exchange.getRequestBody().read(buffer) != -1) { /* Consume the discovery request. */ }
                byte[] response = this.manifest.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders("POST".equals(exchange.getRequestMethod()) ? 200 : 405, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        }

        private static String path(String path) {
            return path.startsWith("/") ? path : "/" + path;
        }

        @Override
        public void close() {
            this.server.stop(0);
        }
    }
}
