/*
 * Koekiebox CONFIDENTIAL
 *
 * [2012] - [2026] Koekiebox B.V.
 * All Rights Reserved.
 *
 * NOTICE: All information contained herein is, and remains the property
 * of Koekiebox and its suppliers, if any. The intellectual and
 * technical concepts contained herein are proprietary to Koekiebox
 * and its suppliers and may be covered by trade secret or copyright law.
 * Dissemination of this information or reproduction of this material is strictly
 * forbidden unless prior written permission is obtained from Koekiebox.
 */

package com.fluidbpm.ws.client.v1.config;

import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibrary;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibraryTaskIdentifier;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibraryTaskIdentifier.ThirdPartyLibraryTaskType;
import com.fluidbpm.ws.client.FluidClientException;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.*;

/** Tests the client wire contract; server registration is covered by integration tests. */
public class TestThirdPartyLibraryClientContract {
    private static final String TICKET = "library-contract-ticket";
    private static final String UPSERT_PATH = "/fluid-ws/v1/configuration/third_party_library_upsert";
    private HttpServer server;
    private String url;
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    private volatile JsonObject response;
    private volatile Throwable fixtureFailure;

    @Before
    public void start() throws Exception {
        response = storedLibrary().toJsonObject();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/fluid-ws/";
    }

    @After
    public void stop() {
        if (server != null) server.stop(0);
        if (fixtureFailure != null) throw new AssertionError("HTTP fixture failed", fixtureFailure);
    }

    @Test(timeout = 10000)
    public void defaultUpsertUsesUploadedLibraryAndDecodesStoredMetadata() {
        ThirdPartyLibrary library = uploadedLibrary();
        try (ConfigurationClient client = new ConfigurationClient(url, TICKET)) {
            assertStoredLibrary(client.upsertThirdPartyLibrary(library));
        }
        assertUploadedLibraryRequest(false, library);
    }

    @Test(timeout = 10000)
    public void explicitFalseUsesUploadedLibrary() {
        ThirdPartyLibrary library = uploadedLibrary();
        try (ConfigurationClient client = new ConfigurationClient(url, TICKET)) {
            assertStoredLibrary(client.upsertThirdPartyLibrary(library, false));
        }
        assertUploadedLibraryRequest(false, library);
    }

    @Test(timeout = 10000)
    public void externalRefreshSendsTrueWithoutRequiringUploadedContent() {
        ThirdPartyLibrary library = new ThirdPartyLibrary();
        library.setDescription("Refresh existing external runner");
        try (ConfigurationClient client = new ConfigurationClient(url, TICKET)) {
            assertStoredLibrary(client.upsertThirdPartyLibrary(library, true));
        }
        Request request = assertUpsertRequest(true);
        assertEquals(library.getDescription(), request.body.get("description").getAsString());
        assertTrue("Runner refresh does not upload a library", !request.body.has("libraryDataBase64")
                || request.body.get("libraryDataBase64").isJsonNull());
    }

    @Test(timeout = 10000)
    public void refreshPropagatesValidationFailuresWithoutRetrying() {
        for (String message : new String[]{"Unknown runner action type", "Task identifier has a conflicting action type"}) {
            assertServerFailure(FluidClientException.ErrorCode.FIELD_VALIDATE, message);
        }
        assertEquals(2, requests.size());
    }

    @Test(timeout = 10000)
    public void refreshPropagatesPermissionFailuresWithoutRetrying() {
        assertServerFailure(FluidClientException.ErrorCode.PERMISSION_DENIED, "Library editing is not permitted");
        assertEquals(1, requests.size());
    }

    @Test(timeout = 10000)
    public void readsAllFiveActionTypesWithLibraryIdsAndWebActionForms() {
        String[] types = {"CustomProgram", "CustomWebAction", "CustomScheduledAction",
                "CalculatedFieldAction", "CustomViewFilter"};
        JsonArray listing = new JsonArray();
        for (int index = 0; index < types.length; index++) {
            JsonObject identifier = new JsonObject();
            identifier.addProperty("id", 100L + index);
            identifier.addProperty("thirdPartyLibraryId", 73L);
            identifier.addProperty("taskIdentifier", "Test " + types[index]);
            identifier.addProperty("thirdPartyLibraryTaskType", types[index]);
            if ("CustomWebAction".equals(types[index])) {
                JsonArray forms = new JsonArray();
                JsonObject form = new JsonObject();
                form.addProperty("id", 40L);
                form.addProperty("formType", "Runner action form");
                forms.add(form);
                identifier.add("formDefinitions", forms);
            }
            listing.add(identifier);
        }
        JsonObject payload = new JsonObject();
        payload.add("listing", listing);
        payload.addProperty("listingCount", types.length);
        response = payload;

        try (ConfigurationClient client = new ConfigurationClient(url, TICKET)) {
            List<ThirdPartyLibraryTaskIdentifier> identifiers = client.getAllThirdPartyTaskIdentifiers();
            assertEquals(5, identifiers.size());
            for (int index = 0; index < types.length; index++) {
                ThirdPartyLibraryTaskIdentifier identifier = identifiers.get(index);
                assertEquals(Long.valueOf(100L + index), identifier.getId());
                assertEquals(Long.valueOf(73L), identifier.getThirdPartyLibraryId());
                assertEquals("Test " + types[index], identifier.getTaskIdentifier());
                assertEquals(ThirdPartyLibraryTaskType.valueOf(types[index]), identifier.getThirdPartyLibraryTaskType());
                if (identifier.getThirdPartyLibraryTaskType() == ThirdPartyLibraryTaskType.CustomWebAction) {
                    assertEquals(1, identifier.getFormDefinitions().size());
                    assertEquals(Long.valueOf(40L), identifier.getFormDefinitions().get(0).getId());
                    assertEquals("Runner action form", identifier.getFormDefinitions().get(0).getFormType());
                } else {
                    assertTrue(identifier.getFormDefinitions() == null || identifier.getFormDefinitions().isEmpty());
                }
            }
        }
        assertEquals(1, requests.size());
        Request request = requests.get(0);
        assertEquals("POST", request.method);
        assertEquals("/fluid-ws/v1/configuration/get_all_third_party_task_identifiers", request.path);
        assertEquals(TICKET, request.body.get("serviceTicket").getAsString());
    }

    private void assertServerFailure(int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("errorCode", code);
        error.addProperty("errorMessage", message);
        response = error;
        int requestsBefore = requests.size();
        try (ConfigurationClient client = new ConfigurationClient(url, TICKET)) {
            try {
                client.upsertThirdPartyLibrary(new ThirdPartyLibrary(), true);
                fail("Expected server failure to reach the caller");
            } catch (FluidClientException actual) {
                assertEquals(code, actual.getErrorCode());
                assertEquals(message, actual.getMessage());
            }
        }
        assertEquals(requestsBefore + 1, requests.size());
        assertEquals("upsert_from_external_runner=true", requests.get(requestsBefore).query);
    }

    private void assertUploadedLibraryRequest(boolean external, ThirdPartyLibrary library) {
        Request request = assertUpsertRequest(external);
        assertEquals(Long.valueOf(17L), Long.valueOf(request.body.get("id").getAsLong()));
        assertEquals(library.getFilename(), request.body.get("filename").getAsString());
        assertEquals(library.getDescription(), request.body.get("description").getAsString());
        assertEquals(library.getLibraryDataBase64(), request.body.get("libraryDataBase64").getAsString());
        assertTrue(request.body.get("addToolsToClassPath").getAsBoolean());
    }

    private Request assertUpsertRequest(boolean external) {
        assertEquals(1, requests.size());
        Request request = requests.get(0);
        assertEquals("PUT", request.method);
        assertEquals(UPSERT_PATH, request.path);
        assertEquals("upsert_from_external_runner=" + external, request.query);
        assertTrue(request.contentType.startsWith("application/json"));
        assertEquals(TICKET, request.body.get("serviceTicket").getAsString());
        return request;
    }

    private static ThirdPartyLibrary uploadedLibrary() {
        ThirdPartyLibrary library = new ThirdPartyLibrary(17L);
        library.setFilename("uploaded-runner.jar");
        library.setDescription("Uploaded runner");
        library.setLibraryData(new byte[]{1, 2, 3});
        library.setAddToolsToClassPath(true);
        library.setServiceTicket("stale-ticket");
        return library;
    }

    private static ThirdPartyLibrary storedLibrary() {
        ThirdPartyLibrary library = new ThirdPartyLibrary(73L);
        library.setFilename("stored-runner.json");
        library.setDescription("Stored runner");
        library.setLibraryData(new byte[]{4, 5, 6});
        library.setSha256sum("stored-checksum");
        library.setAddToolsToClassPath(false);
        library.setDateCreated(new Date(1000L));
        library.setDateLastUpdated(new Date(2000L));
        return library;
    }

    private static void assertStoredLibrary(ThirdPartyLibrary result) {
        ThirdPartyLibrary expected = storedLibrary();
        assertEquals(expected.getId(), result.getId());
        assertEquals(expected.getFilename(), result.getFilename());
        assertEquals(expected.getDescription(), result.getDescription());
        assertEquals(expected.getLibraryDataBase64(), result.getLibraryDataBase64());
        assertEquals(expected.getSha256sum(), result.getSha256sum());
        assertEquals(expected.isAddToolsToClassPath(), result.isAddToolsToClassPath());
        assertEquals(expected.getDateCreated(), result.getDateCreated());
        assertEquals(expected.getDateLastUpdated(), result.getDateLastUpdated());
    }

    private void respond(HttpExchange exchange) throws IOException {
        try {
            requests.add(new Request(exchange));
            byte[] output = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, output.length);
            exchange.getResponseBody().write(output);
        } catch (Throwable failure) {
            fixtureFailure = failure;
            exchange.sendResponseHeaders(500, -1);
        } finally {
            exchange.close();
        }
    }

    private static final class Request {
        final String method;
        final String path;
        final String query;
        final String contentType;
        final JsonObject body;

        Request(HttpExchange exchange) throws IOException {
            method = exchange.getRequestMethod();
            path = exchange.getRequestURI().getPath();
            query = exchange.getRequestURI().getRawQuery();
            contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = exchange.getRequestBody().read(buffer)) != -1) bytes.write(buffer, 0, count);
            body = JsonParser.parseString(new String(bytes.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }
}
