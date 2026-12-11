/*
 * Koekiebox CONFIDENTIAL
 *
 * [2012] - [2026] Koekiebox B.V.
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

package com.fluidbpm.ws.client.v1.schedule;

import com.fluidbpm.program.api.vo.schedule.Schedule;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibrary;
import com.fluidbpm.ws.client.FluidClientException;
import com.fluidbpm.ws.client.migrator.MigratorConfig;
import com.fluidbpm.ws.client.migrator.MigratorPlan;
import com.fluidbpm.ws.client.migrator.MigratorSchedule;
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
import java.util.List;

import static org.junit.Assert.*;

/**
 * Exercises real HTTP requests against a local fixture; no Fluid server is needed.
 */
public class TestScheduleClient {
    private HttpServer server;
    private String url;
    private final List<String> paths = new ArrayList<>();
    private final List<String> methods = new ArrayList<>();
    private final List<JsonObject> bodies = new ArrayList<>();
    private JsonObject saved;
    private int creates;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/fluid-ws/";
    }

    @After
    public void stop() {
        if (server != null) server.stop(0);
    }

    @Test(timeout = 10000)
    public void sendsAuthenticatedPutAndDecodesStoredDefinition() {
        try (ScheduleClient client = new ScheduleClient(url, "schedule-ticket")) {
            Schedule request = definition("Daily");
            Schedule result = client.upsertSchedule(request);
            assertEquals(Long.valueOf(73L), result.getId());
            assertEquals("Rotate Software Schedule", result.getTaskIdentifier());
            assertEquals(Integer.valueOf(2), result.getHour());
            assertEquals(Boolean.TRUE, result.getActive());
            assertEquals("PUT", methods.get(0));
            assertEquals("/fluid-ws/v1/schedule/upsert", paths.get(0));
            assertEquals("schedule-ticket", bodies.get(0).get("serviceTicket").getAsString());
            assertEquals(ThirdPartyLibrary.CustomRunnerType.EXTERNAL,
                    bodies.get(0).get("autoCreateCustomRunnerType").getAsString());
            assertEquals(1, paths.size());
        }
    }

    @Test(timeout = 10000)
    public void repeatedMigrationReturnsConfiguredScheduleWithoutAnUpdateRequest() {
        MigratorSchedule.MigrateOptSchedule options = options("Weekly");
        try (ScheduleClient client = new ScheduleClient(url, "schedule-ticket")) {
            Schedule first = MigratorSchedule.migrateSchedule(client, options);
            saved.addProperty("hour", 9);
            saved.addProperty("minute", 45);
            saved.addProperty("active", false);
            Schedule second = MigratorSchedule.migrateSchedule(client, options);
            assertEquals(first.getId(), second.getId());
            assertEquals(Integer.valueOf(9), second.getHour());
            assertEquals(Integer.valueOf(45), second.getMinute());
            assertEquals(Boolean.FALSE, second.getActive());
            assertEquals(1, creates);
            assertEquals(2, paths.size());
            assertEquals(paths.get(0), paths.get(1));
            assertEquals("Weekly", bodies.get(0).get("scheduleType").getAsString());
            assertEquals(1, bodies.get(0).get("dayInWeek").getAsInt());
            assertFalse(bodies.get(1).has("id"));
        }
    }

    @Test(timeout = 10000)
    public void migrationPlanCreatesSchedulesAfterConfiguration() {
        MigratorPlan.MigrateOptPlan plan = MigratorPlan.MigrateOptPlan.builder()
                .config(MigratorConfig.MigrateOptConfig.builder().privateLabel("Pericard").build())
                .schedules(new MigratorSchedule.MigrateOptSchedule[]{options("Monthly")})
                .build();
        MigratorPlan.migrate(url, "plan-ticket", plan);
        assertEquals(2, paths.size());
        assertTrue(paths.get(0).contains("config"));
        assertEquals("/fluid-ws/v1/schedule/upsert", paths.get(1));
        assertEquals("plan-ticket", bodies.get(1).get("serviceTicket").getAsString());
        assertEquals("Monthly", bodies.get(1).get("scheduleType").getAsString());
        assertEquals(1, bodies.get(1).get("dayInMonth").getAsInt());
    }

    @Test(timeout = 10000)
    public void plansWithoutScheduleDefinitionsMakeNoRequests() {
        MigratorPlan.migrate(url, "plan-ticket", MigratorPlan.MigrateOptPlan.builder().build());
        MigratorPlan.migrate(url, "plan-ticket", MigratorPlan.MigrateOptPlan.builder()
                .schedules(new MigratorSchedule.MigrateOptSchedule[0]).build());
        assertTrue(paths.isEmpty());
    }

    @Test
    public void migrationPropagatesBackendFailures() {
        FluidClientException failure = new FluidClientException(
                "Schedule title conflict", FluidClientException.ErrorCode.DUPLICATE
        );
        try (ScheduleClient client = new ScheduleClient(url, "schedule-ticket") {
            @Override
            public Schedule upsertSchedule(Schedule schedule) {
                throw failure;
            }
        }) {
            try {
                MigratorSchedule.migrateSchedule(client, options("Daily"));
                fail("A conflict must stop the migration");
            } catch (FluidClientException actual) {
                assertSame(failure, actual);
            }
        }
        assertTrue(paths.isEmpty());
    }

    @Test(timeout = 10000)
    public void explicitNullActivePassesThroughMigrationForServerValidation() {
        try (ScheduleClient client = new ScheduleClient(url, "schedule-ticket")) {
            MigratorSchedule.MigrateOptSchedule options = options("Daily");
            options.setActive(null);
            MigratorSchedule.migrateSchedule(client, options);
            assertTrue(bodies.get(0).get("active").isJsonNull());
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int read;
        while ((read = exchange.getRequestBody().read(buffer)) != -1) {
            body.write(buffer, 0, read);
        }

        JsonObject request = new JsonParser().parse(
                new String(body.toByteArray(), StandardCharsets.UTF_8)
        ).getAsJsonObject();
        paths.add(exchange.getRequestURI().getPath());
        methods.add(exchange.getRequestMethod());
        bodies.add(request);

        JsonObject response = request;
        if (exchange.getRequestURI().getPath().endsWith("/schedule/upsert")) {
            if (saved == null) {
                saved = new JsonParser().parse(request.toString()).getAsJsonObject();
                saved.addProperty("id", 73L);
                creates++;
            }
            response = saved;
        }

        byte[] output = response.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, output.length);
        exchange.getResponseBody().write(output);
        exchange.close();
    }

    private static Schedule definition(String type) {
        Schedule schedule = new Schedule();
        schedule.setTitle("Software key rotation - " + type);
        schedule.setTaskIdentifier("Rotate Software Schedule");
        schedule.setScheduleType(type);
        schedule.setHour(2);
        schedule.setMinute(0);
        schedule.setAutoCreateCustomRunnerType(ThirdPartyLibrary.CustomRunnerType.EXTERNAL);
        return schedule;
    }

    private static MigratorSchedule.MigrateOptSchedule options(String type) {
        return MigratorSchedule.MigrateOptSchedule.builder()
                .title("Software key rotation - " + type)
                .description("Rotate software DEKs")
                .taskIdentifier("Rotate Software Schedule")
                .scheduleType(type)
                .hour(2)
                .minute(0)
                .dayInWeek("Weekly".equals(type) ? 1 : null)
                .dayInMonth("Monthly".equals(type) ? 1 : null)
                .autoCreateCustomRunnerType(ThirdPartyLibrary.CustomRunnerType.EXTERNAL)
                .build();
    }
}
