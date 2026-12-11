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

package com.fluidbpm.ws.client.migrator;

import com.fluidbpm.program.api.vo.schedule.Schedule;
import com.fluidbpm.ws.client.v1.schedule.ScheduleClient;
import lombok.Builder;
import lombok.Data;

/**
 * Migration class for schedule definitions. Existing schedule configuration is retained.
 *
 * @see Schedule
 * @see ScheduleClient
 */
public final class MigratorSchedule {
    private MigratorSchedule() {
    }

    /**
     * Options for creating a missing schedule and registering its custom program.
     */
    @Builder
    @Data
    public static final class MigrateOptSchedule {
        private String title;
        private String description;
        private String scheduleType;
        private String taskIdentifier;
        private Integer hour;
        private Integer minute;
        private Integer dayInWeek;
        private Integer dayInMonth;

        @Builder.Default
        private Boolean active = Boolean.TRUE;
        private String autoCreateCustomRunnerType;
    }

    /**
     * Migrate a schedule, preserving existing timing and active state on repeat migrations.
     *
     * @param sc The schedule client.
     * @param opts The schedule migration options.
     * @return The existing or newly created schedule.
     */
    public static Schedule migrateSchedule(
            ScheduleClient sc, MigrateOptSchedule opts
    ) {
        if (sc == null || opts == null) {
            throw new IllegalArgumentException("Schedule client and migration options are required");
        }

        Schedule schedule = new Schedule();
        schedule.setTitle(opts.title);
        schedule.setDescription(opts.description);
        schedule.setScheduleType(opts.scheduleType);
        schedule.setTaskIdentifier(opts.taskIdentifier);
        schedule.setHour(opts.hour);
        schedule.setMinute(opts.minute);
        schedule.setDayInWeek(opts.dayInWeek);
        schedule.setDayInMonth(opts.dayInMonth);
        schedule.setActive(opts.active);
        schedule.setAutoCreateCustomRunnerType(opts.autoCreateCustomRunnerType);

        return sc.upsertSchedule(schedule);
    }
}
