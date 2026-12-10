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
import com.fluidbpm.program.api.vo.ws.WS;
import com.fluidbpm.ws.client.v1.ABaseClientWS;

/**
 * Java Web Service Client for {@code Schedule} definitions.
 * Creates definitions without executing scheduled programs.
 *
 * @see Schedule
 * @see WS.Path.Schedule
 * @see ABaseClientWS
 */
public class ScheduleClient extends ABaseClientWS {

    /**
     * Constructor that sets the Service Ticket from authentication.
     *
     * @param endpointBaseUrl URL to base endpoint.
     * @param serviceTicket The Server issued Service Ticket.
     */
    public ScheduleClient(String endpointBaseUrl, String serviceTicket) {
        super(endpointBaseUrl);

        this.setServiceTicket(serviceTicket);
    }

    /**
     * Creates a definition when its title is absent, otherwise returns the existing
     * definition unchanged. A title already assigned to a different schedule type
     * or task identifier is rejected by the server.
     *
     * @param schedule The definition and optional custom-program registration mode.
     * @return The existing or newly created schedule, including its ID.
     * @see Schedule
     */
    public Schedule upsertSchedule(Schedule schedule) {
        if (schedule == null) throw new IllegalArgumentException("Schedule definition is required");

        schedule.setServiceTicket(this.serviceTicket);

        return new Schedule(this.putJson(schedule, WS.Path.Schedule.Version1.upsertSchedule()));
    }
}
