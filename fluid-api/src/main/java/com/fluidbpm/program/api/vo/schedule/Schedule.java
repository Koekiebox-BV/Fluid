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

package com.fluidbpm.program.api.vo.schedule;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fluidbpm.program.api.vo.ABaseFluidGSONObject;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Getter;
import lombok.Setter;

import javax.xml.bind.annotation.XmlRootElement;
import javax.xml.bind.annotation.XmlTransient;

/**
 * A Daily, Weekly or Monthly schedule definition. Timing uses the FlowJob server's
 * local time. A definition is created only when its title is absent;
 * an existing matching definition keeps its configured timing and active state.
 *
 * @see ABaseFluidGSONObject
 */
@Getter
@Setter
@XmlRootElement
public class Schedule extends ABaseFluidGSONObject {
    private static final long serialVersionUID = 1L;

    private String title;
    private String description;
    private String scheduleType;
    private String taskIdentifier;
    private Integer hour;
    private Integer minute;
    private Integer dayInWeek;
    private Integer dayInMonth;
    private Boolean active = Boolean.TRUE;
    private String autoCreateCustomRunnerType;

    /**
     * Supported schedule intervals.
     */
    public static final class Type {
        public static final String DAILY = "Daily";
        public static final String WEEKLY = "Weekly";
        public static final String MONTHLY = "Monthly";

        private Type() {
        }
    }

    /**
     * The JSON mapping for the {@code Schedule} object.
     */
    public static final class JSONMapping {
        public static final String TITLE = "title";
        public static final String DESCRIPTION = "description";
        public static final String SCHEDULE_TYPE = "scheduleType";
        public static final String TASK_IDENTIFIER = "taskIdentifier";
        public static final String HOUR = "hour";
        public static final String MINUTE = "minute";
        public static final String DAY_IN_WEEK = "dayInWeek";
        public static final String DAY_IN_MONTH = "dayInMonth";
        public static final String ACTIVE = "active";
        public static final String AUTO_CREATE_CUSTOM_RUNNER_TYPE = "autoCreateCustomRunnerType";

        private JSONMapping() {
        }
    }

    /**
     * Default constructor.
     */
    public Schedule() {
        super();
    }

    /**
     * Sets the unique schedule identifier.
     *
     * @param scheduleId The schedule primary key.
     */
    public Schedule(Long scheduleId) {
        super();
        this.setId(scheduleId);
    }

    /**
     * Populates local variables with {@code jsonObject}.
     *
     * @param jsonObject The JSON object.
     */
    public Schedule(JsonObject jsonObject) {
        super(jsonObject);
        if (this.jsonObject == null) return;

        this.setTitle(this.getAsStringNullSafe(JSONMapping.TITLE));
        this.setDescription(this.getAsStringNullSafe(JSONMapping.DESCRIPTION));
        this.setScheduleType(this.getAsStringNullSafe(JSONMapping.SCHEDULE_TYPE));
        this.setTaskIdentifier(this.getAsStringNullSafe(JSONMapping.TASK_IDENTIFIER));
        this.setHour(this.getAsIntegerExact(JSONMapping.HOUR));
        this.setMinute(this.getAsIntegerExact(JSONMapping.MINUTE));
        this.setDayInWeek(this.getAsIntegerExact(JSONMapping.DAY_IN_WEEK));
        this.setDayInMonth(this.getAsIntegerExact(JSONMapping.DAY_IN_MONTH));
        this.setAutoCreateCustomRunnerType(this.getAsStringNullSafe(JSONMapping.AUTO_CREATE_CUSTOM_RUNNER_TYPE));

        if (jsonObject.has(JSONMapping.ACTIVE)) {
            JsonElement value = jsonObject.get(JSONMapping.ACTIVE);
            if (value.isJsonNull()) {
                this.setActive(null);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
                this.setActive(value.getAsBoolean());
            } else {
                throw new IllegalArgumentException("Schedule active must be a boolean");
            }
        }
    }

    /**
     * Reads a whole number without truncation or string conversion.
     *
     * @param name The JSON field name.
     * @return The integer value, or {@code null} when the field is absent or null.
     */
    private Integer getAsIntegerExact(String name) {
        JsonElement value = this.jsonObject.get(name);
        if (value == null || value.isJsonNull()) return null;

        try {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                throw new ArithmeticException();
            }
            return value.getAsBigDecimal().intValueExact();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Schedule " + name + " must be a whole number");
        }
    }

    /**
     * Conversion to {@code JsonObject} from Java object.
     *
     * @return {@code JsonObject} representation of {@code Schedule}.
     */
    @Override
    @XmlTransient
    @JsonIgnore
    public JsonObject toJsonObject() {
        JsonObject returnVal = super.toJsonObject();

        this.setAsProperty(JSONMapping.TITLE, returnVal, this.getTitle());
        this.setAsProperty(JSONMapping.DESCRIPTION, returnVal, this.getDescription());
        this.setAsProperty(JSONMapping.SCHEDULE_TYPE, returnVal, this.getScheduleType());
        this.setAsProperty(JSONMapping.TASK_IDENTIFIER, returnVal, this.getTaskIdentifier());
        this.setAsProperty(JSONMapping.HOUR, returnVal, this.getHour());
        this.setAsProperty(JSONMapping.MINUTE, returnVal, this.getMinute());
        this.setAsProperty(JSONMapping.DAY_IN_WEEK, returnVal, this.getDayInWeek());
        this.setAsProperty(JSONMapping.DAY_IN_MONTH, returnVal, this.getDayInMonth());

        // Explicit null remains distinct from an omitted active property (default true).
        returnVal.addProperty(JSONMapping.ACTIVE, this.getActive());
        this.setAsProperty(JSONMapping.AUTO_CREATE_CUSTOM_RUNNER_TYPE, returnVal, this.getAutoCreateCustomRunnerType());

        return returnVal;
    }
}
