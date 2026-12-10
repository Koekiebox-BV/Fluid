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
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Tests schedule JSON conversion and validation of timing and registration fields.
 */
public class TestSchedule {

    @Test
    public void definitionsRoundTripWithoutLosingTimingOrRegistrationData() {
        for (String type : new String[]{Schedule.Type.DAILY, Schedule.Type.WEEKLY, Schedule.Type.MONTHLY}) {
            Schedule original = new Schedule(41L);
            original.setServiceTicket("test-ticket");
            original.setTitle("Rotation - " + type);
            original.setDescription("Software DEK rotation");
            original.setScheduleType(type);
            original.setTaskIdentifier("Rotate Software Schedule");
            original.setHour(0);
            original.setMinute(17);
            original.setDayInWeek(Schedule.Type.WEEKLY.equals(type) ? 1 : null);
            original.setDayInMonth(Schedule.Type.MONTHLY.equals(type) ? 28 : null);
            original.setActive(false);
            original.setAutoCreateCustomRunnerType(ThirdPartyLibrary.CustomRunnerType.EXTERNAL);

            Schedule restored = new Schedule(original.toJsonObject());
            assertEquals(original.toJsonObject(), restored.toJsonObject());
            assertEquals(Integer.valueOf(0), restored.getHour());
            assertEquals(Boolean.FALSE, restored.getActive());
            assertEquals(original.getDayInWeek(), restored.getDayInWeek());
            assertEquals(original.getDayInMonth(), restored.getDayInMonth());
        }
    }

    @Test
    public void omittedTimingRemainsMissingAndExplicitNullActiveIsNotReenabled() {
        Schedule omitted = new Schedule(new JsonObject());
        assertNull(omitted.getHour());
        assertNull(omitted.getMinute());
        assertNull(omitted.getDayInWeek());
        assertNull(omitted.getDayInMonth());
        assertEquals(Boolean.TRUE, omitted.getActive());
        omitted.setActive(null);
        assertNull(new Schedule(omitted.toJsonObject()).getActive());

        JsonObject input = new JsonObject();
        input.add("hour", JsonNull.INSTANCE);
        assertNull(new Schedule(input).getHour());
    }

    @Test
    public void malformedActiveDoesNotSilentlyDisableASchedule() {
        for (String invalid : new String[]{
                "1", "0", "[]", "{}", "\"true\"", "\"false\"", "\"junk\""
        }) {
            JsonObject input = new JsonParser().parse("{\"active\":" + invalid + "}").getAsJsonObject();
            try {
                new Schedule(input);
                fail("Malformed active value accepted");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("active"));
            }
        }
    }

    @Test
    public void malformedTimingDoesNotBecomeAValidInteger() {
        for (String field : new String[]{"hour", "minute", "dayInWeek", "dayInMonth"}) {
            for (String invalid : new String[]{
                    "1.5", "2147483648", "-2147483649", "true", "[]", "{}", "\"2\"", "\"NaN\""
            }) {
                JsonObject input = new JsonParser().parse(
                        "{\"" + field + "\":" + invalid + "}"
                ).getAsJsonObject();
                try {
                    new Schedule(input);
                    fail("Invalid " + field + " accepted: " + invalid);
                } catch (IllegalArgumentException expected) {
                    assertTrue(expected.getMessage().contains(field));
                }
            }
        }
    }
}
