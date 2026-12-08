package com.fluidbpm.ws.client.migrator;

import com.fluidbpm.program.api.vo.flow.Flow;
import com.fluidbpm.program.api.vo.flow.FlowStep;
import com.fluidbpm.ws.client.FluidClientException;
import com.fluidbpm.ws.client.v1.flow.FlowClient;
import com.fluidbpm.ws.client.v1.flow.FlowStepClient;
import org.junit.Test;

import static org.junit.Assert.*;

/** Offline checks: no server or mailbox connection is required. */
public class TestMigratorFlowMailCapture {
    @Test
    public void createsCaptureSourceWithoutCallingRuleServices() {
        RecordingFlows flows = new RecordingFlows();
        RecordingSteps steps = new RecordingSteps();

        // A null rule client proves that Mail Capture does not use any rule service.
        MigratorFlow.migrateFlow(flows, steps, null, plan());

        assertEquals(1, steps.creates);
        assertEquals("MailCapture", steps.saved.getFlowStepType());
        assertEquals("Capture Inbound Email", steps.saved.getName());
        assertSame(flows.saved, steps.saved.getFlow());
        assertNull(steps.saved.getStepProperties());
    }

    @Test
    public void repeatMigrationReadsExistingStepWithoutUpdatingConfiguration() {
        RecordingFlows flows = new RecordingFlows();
        RecordingSteps steps = new RecordingSteps();
        MigratorFlow.migrateFlow(flows, steps, null, plan());
        FlowStep configuredStep = steps.saved;
        configuredStep.setDescription("Mailbox configured by administrator");

        MigratorFlow.migrateFlow(flows, steps, null, plan());

        assertSame(configuredStep, steps.saved);
        assertEquals("Mailbox configured by administrator", steps.saved.getDescription());
        assertEquals(2, steps.creates);
        assertEquals(1, steps.reads);
        assertEquals(1, flows.reads);
    }

    @Test
    public void rejectsCaptureRulesBeforeCreatingStep() {
        for (int ruleKind = 0; ruleKind < 3; ruleKind++) {
            MigratorFlow.MigrateOptFlow opts = plan();
            MigratorFlow.MigrateOptFlowStep capture = opts.getFlowSteps()[0];
            String[] rules = {"ROUTE TO 'Elsewhere'"};
            if (ruleKind == 0) capture.setFlowRulesEntry(rules);
            if (ruleKind == 1) capture.setFlowRulesView(rules);
            if (ruleKind == 2) capture.setFlowRulesExit(rules);
            RecordingSteps steps = new RecordingSteps();
            try {
                MigratorFlow.migrateFlow(new RecordingFlows(), steps, null, opts);
                fail("Mail Capture routing must be configured on Introduction");
            } catch (FluidClientException expected) {
                assertEquals(FluidClientException.ErrorCode.ILLEGAL_STATE_ERROR, expected.getErrorCode());
                assertTrue(expected.getMessage().contains("Introduction"));
            }
            assertEquals(0, steps.creates);
        }
    }

    @Test
    public void nonDuplicateCreateFailuresAreNotSwallowed() {
        RecordingSteps steps = new RecordingSteps();
        steps.failure = new FluidClientException("Backend does not support capture", FluidClientException.ErrorCode.ILLEGAL_STATE_ERROR);
        try {
            MigratorFlow.migrateFlow(new RecordingFlows(), steps, null, plan());
            fail("Migration must report backend failures");
        } catch (FluidClientException expected) {
            assertSame(steps.failure, expected);
        }
        assertEquals(0, steps.reads);
    }

    private static MigratorFlow.MigrateOptFlow plan() {
        return MigratorFlow.MigrateOptFlow.builder()
                .flowName("Content Ingestion")
                .flowSteps(new MigratorFlow.MigrateOptFlowStep[]{
                        MigratorFlow.MigrateOptFlowStep.builder()
                                .stepName("Capture Inbound Email")
                                .stepDescription("Configure the inactive mailbox in Admin.")
                                .stepType(MigratorFlow.StepType.MailCapture)
                                .build()
                }).build();
    }

    private static FluidClientException duplicate() {
        return new FluidClientException("Already exists", FluidClientException.ErrorCode.DUPLICATE);
    }

    private static final class RecordingFlows extends FlowClient {
        private Flow saved;
        private int reads;

        private RecordingFlows() { super("https://unused.invalid/", "unused"); }

        @Override public Flow createFlow(Flow flow) {
            if (saved != null) throw duplicate();
            saved = flow;
            saved.setId(41L);
            return saved;
        }

        @Override public Flow getFlowByName(String name) {
            assertEquals(saved.getName(), name);
            reads++;
            return saved;
        }
    }

    private static final class RecordingSteps extends FlowStepClient {
        private FlowStep saved;
        private int creates;
        private int reads;
        private FluidClientException failure;

        private RecordingSteps() { super("https://unused.invalid/", "unused"); }

        @Override public FlowStep createFlowStep(FlowStep step) {
            creates++;
            if (failure != null) throw failure;
            if (saved != null) throw duplicate();
            saved = step;
            saved.setId(42L);
            return saved;
        }

        @Override public FlowStep getFlowStepByStep(FlowStep step) {
            assertEquals(saved.getName(), step.getName());
            assertSame(saved.getFlow(), step.getFlow());
            reads++;
            return saved;
        }

        @Override public FlowStep updateFlowStep(FlowStep step) {
            throw new AssertionError("A migration must preserve configured mailbox settings");
        }
    }
}
