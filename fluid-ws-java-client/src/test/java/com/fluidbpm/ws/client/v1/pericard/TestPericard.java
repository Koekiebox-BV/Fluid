/*
 * Koekiebox CONFIDENTIAL
 *
 * [2012] - [2027] Koekiebox (Pty) Ltd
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

package com.fluidbpm.ws.client.v1.pericard;

import com.fluidbpm.program.api.util.UtilGlobal;
import com.fluidbpm.program.api.vo.attachment.Attachment;
import com.fluidbpm.program.api.vo.field.Field;
import com.fluidbpm.program.api.vo.field.MultiChoice;
import com.fluidbpm.program.api.vo.field.TableField;
import com.fluidbpm.program.api.vo.flow.JobView;
import com.fluidbpm.program.api.vo.form.Form;
import com.fluidbpm.program.api.vo.form.TableRecord;
import com.fluidbpm.program.api.vo.historic.FormFlowHistoricData;
import com.fluidbpm.program.api.vo.historic.FormHistoricData;
import com.fluidbpm.program.api.vo.item.CustomWebAction;
import com.fluidbpm.program.api.vo.item.FluidItem;
import com.fluidbpm.program.api.vo.item.FluidItemListing;
import com.fluidbpm.program.api.vo.thirdpartylib.ThirdPartyLibrary;
import com.fluidbpm.program.api.vo.userquery.UserQuery;
import com.fluidbpm.ws.client.FluidClientException;
import com.fluidbpm.ws.client.v1.asn1der.ASNGlobal;
import com.fluidbpm.ws.client.v1.asn1der.vo.RequestObject;
import com.fluidbpm.ws.client.v1.asn1der.vo.transmission.BaseTransmission;
import com.fluidbpm.ws.client.v1.asn1der.vo.transmission.PayloadPopulate;
import com.fluidbpm.ws.client.v1.asn1der.ws.ABaseTestASNDER;
import com.fluidbpm.ws.client.v1.asn1der.ws.WebSocketASNDERClient;
import com.fluidbpm.ws.client.v1.config.ConfigurationClient;
import com.fluidbpm.ws.client.v1.config.GlobalFieldClient;
import com.fluidbpm.ws.client.v1.crypto.KeystoreTestUtil;
import com.fluidbpm.ws.client.v1.crypto.KeystoreUtil;
import com.fluidbpm.ws.client.v1.crypto.asymmetric.pgp.PGPUtil;
import com.fluidbpm.ws.client.v1.flow.FlowStepClient;
import com.fluidbpm.ws.client.v1.form.FormContainerClient;
import com.fluidbpm.ws.client.v1.form.FormDefinitionClient;
import com.fluidbpm.ws.client.v1.sqlutil.SQLUtilClient;
import com.fluidbpm.ws.client.v1.stats.PerfStats;
import com.fluidbpm.ws.client.v1.user.UserClient;
import com.fluidbpm.ws.client.v1.userquery.UserQueryClient;
import com.google.common.io.BaseEncoding;
import junit.framework.TestCase;
import lombok.extern.java.Log;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.junit.After;
import org.junit.Before;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.fluidbpm.ws.client.FluidClientException.ErrorCode.NO_RESULT;
import static org.bouncycastle.jce.provider.BouncyCastleProvider.PROVIDER_NAME;

/**
 * Integration test suite for Pericard request workflows that are executed through the ASNDER
 * client stack.
 *
 * The tests cover organization and keystore onboarding, HSM host configuration, generation and
 * import of cryptographic material, PGP key handling, terminal master key import, asymmetric HSM
 * key pair generation, and HSM-backed certificate provisioning.
 *
 * The suite exercises maker/checker approval flows, generated child requests, query-based polling,
 * and form mutation to validate that Pericard-related request types can be created, processed,
 * approved, and resolved as expected.
 */
@Log
public class TestPericard extends ABaseTestASNDER {
    private PericardTlsFixture externalHsmTls;
    private String lastKeystoreOrg;
    private String lastKeystoreAlias;
    private String lastHostAlias;
    private String lastZmk;
    private String lastDek;
    private String lastSdek;
    private String lastBdk;
    private final List<Long> lastImportedTerminalIds = new ArrayList<>();
    private String lastPgpKeypair;
    private String lastPgpPublicKey;
    private String lastAsymKeyPairAlias;
    private String lastHsmBackedCertAlias;

    // Sender:
    private PGPUtil.PGPKeyPairResult senderPgpKey;
    private char[] senderPasswordForPgpKP;

    // Receiver:
    private String receiverPgpPublicKey;


    @Override
    @Before
    public void init() {
        // Validate external TLS inputs before any workflow can create an HSM fixture.
        this.externalHsmTls = PericardTlsFixture.configured();
        super.init();
        if (Boolean.getBoolean("fluid.test.pericard.required")) {
            TestCase.assertFalse("Pericard CI requires a live Fluid connection", this.isConnectionInValid);
        }
        if (this.isConnectionInValid) return;

        // Gate every test before nested setup methods and HSM assertions run.
        try (GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET)) {
            boolean enabled = isPericardEnabled(gfc);
            if (Boolean.getBoolean("fluid.test.pericard.required")) {
                TestCase.assertTrue("Pericard CI requires Pericard to be enabled", enabled);
            }
            Assume.assumeTrue("Pericard is not enabled", enabled);
        }
    }

    @Test
    public void testOrgAndKeystoreOnboardRequest() {
        if (this.isConnectionInValid) return;

        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET)
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testOrgAndKeystoreOnboardRequest)");
                return;
            }

            String flowNameOrg = "Organisation Onboard", flowNameKeystore = "Keystore Load";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Organisation Onboard Request"));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Organisation"));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Keystore Request"));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Keystore"));

            JobView viewCheckerOrg = flowStepClient.getStandardJobViewBy(
                    flowNameOrg,
                    "Organisation Onboard Checker",
                    "Organisation Onboard Checker"
            );
            JobView viewProcResultOrg = flowStepClient.getStandardJobViewBy(
                    flowNameOrg,
                    "Organisation Onboard Processed Result",
                    "Organisation Onboard Processed Result"
            );
            JobView viewCheckerKS = flowStepClient.getStandardJobViewBy(
                    flowNameKeystore,
                    "Keystore Load Checker",
                    "Keystore Load Checker"
            );
            JobView viewProcResultKS = flowStepClient.getStandardJobViewBy(
                    flowNameKeystore,
                    "Keystore Load Processed Result",
                    "Keystore Load Processed Result"
            );

            // ASN1DER: create the work-items:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();
            int orgsPPBefore = payPop.getAvailableMultiChoicesForm("Organisation").size();

            sleepForSeconds(1);
            int itemCount = 1, threadCount = 1;
            log.info("Onboard Request!: "+itemCount+", Thread Count: "+threadCount);
            // 1. ORGANISATION ONBOARD:
            FluidItem flItmOrgOnReq = orgOnboardItem(UUID.randomUUID().toString());
            List<Long> createdFormIdsOrg = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameOrg, viewCheckerOrg,
                    () -> flItmOrgOnReq
            );
            TestCase.assertNotNull(createdFormIdsOrg);
            TestCase.assertEquals(itemCount, createdFormIdsOrg.size());

            // Approve the Request to create the org:
            createdFormIdsOrg.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerOrg, viewProcResultOrg);
            });

            String newOrgName = flItmOrgOnReq.getForm().getFieldValueAsString("Entity Name");
            this.lastKeystoreOrg = newOrgName;

            // The Organisation multichoice cache in PayloadPopulate is refreshed asynchronously
            // after the org form is created. Retry until the new org appears or timeout.
            List<String> orgsPP = null;
            for (int attempt = 0; attempt < 10; attempt++) {
                sleepForSeconds(2);
                payPop = derClient.requestFullPayloadPopulate();
                orgsPP = payPop.getAvailableMultiChoicesForm("Organisation");
                if (orgsPP.contains(newOrgName)) break;
                log.info("Org '"+newOrgName+"' not yet in PayloadPopulate (attempt "+(attempt+1)+"/10, have "+orgsPP.size()+")...");
            }
            TestCase.assertNotNull(orgsPP);
            TestCase.assertTrue("New Org '"+newOrgName+"' not found in PayloadPopulate! Only have("+
                    orgsPP.size()+", before "+orgsPPBefore+"): "+orgsPP, orgsPP.contains(newOrgName)
            );

            // 2. REQUEST KEYSTORE:
            String ksType = "PKCS12", ksPass = "testpass", keyPass = "testkey";
            byte[] keystoreBytes;
            int expectedKeystoreEntries = 3;
            try {
                if (this.externalHsmTls != null) {
                    // Import the client identity and server trust exported from this job's HSM image.
                    ksPass = this.externalHsmTls.password();
                    keyPass = ksPass;
                    keystoreBytes = this.externalHsmTls.bytes();
                    expectedKeystoreEntries = this.externalHsmTls.entryCount();
                } else {
                    keystoreBytes = KeystoreTestUtil.testKeystore(
                            ksType, ksPass.toCharArray(), keyPass.toCharArray()
                    );
                }

                String type = KeystoreUtil.detectKeystoreType(keystoreBytes, ksPass.toCharArray());
                TestCase.assertEquals(ksType, type);
            } catch (Exception e) {
                log.severe("Failed to create keystore: "+e.getMessage());
                TestCase.fail("Failed to create keystore: "+e.getMessage());
                return;
            }
            log.info("Keystore: "+keystoreBytes.length+" bytes.");

            // Keystore Request (Load Keystore):
            FluidItem flItmKSLoadReq = ksLoadItem(
                    newOrgName,
                    ksType,
                    PROVIDER_NAME,
                    ksPass,
                    keyPass,
                    UUID.randomUUID().toString(),
                    keystoreBytes
            );
            List<Long> createdFormIdsKS = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameKeystore, viewCheckerKS,
                    () -> flItmKSLoadReq
            );
            TestCase.assertNotNull(createdFormIdsKS);
            TestCase.assertEquals(itemCount, createdFormIdsKS.size());

            // Verify the created keystore:
            FluidItem ksReqById = this.fluidItemByFormId(
                    derClient, createdFormIdsKS.get(0),
                    true// Include route fields.
            );
            TestCase.assertNotNull(ksReqById);
            Form ksReqForm = ksReqById.getForm();
            TestCase.assertNotNull(ksReqForm);
            String keyAlias = ksReqForm.getFieldValueAsString("Alias");
            TestCase.assertNotNull(keyAlias);
            this.lastKeystoreAlias = keyAlias;
            TestCase.assertNotNull(ksReqForm.getFieldValueAsString("Organisation"));
            TestCase.assertNotNull(ksReqForm.getFieldValueAsString("Keystore Type"));
            TestCase.assertNotNull(ksReqForm.getFieldValueAsString("Keystore Provider"));
            TestCase.assertNotNull(ksReqForm.getFieldValueAsString("Keystore Password"));
            TestCase.assertNotNull(ksReqForm.getFieldValueAsString("Keystore Private Key Password"));

            List<Form> tableRecords = this.tableRecords(derClient, ksReqById.getForm(), null);
            TestCase.assertNotNull(tableRecords);
            TestCase.assertEquals(expectedKeystoreEntries, tableRecords.size());

            // Now we have to approve the Keystore.
            List<Form> descKSReq = sqlUtl.getDescendants(
                    ksReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descKSReq);
            TestCase.assertEquals("No Keystore yet!",0, descKSReq.size());

            // Approve the Request to create the keystore!:
            createdFormIdsKS.forEach(id -> {
                approveFormId(derClient, uc, fcc, id, viewCheckerKS, viewProcResultKS);
            });

            // Once approved, we have the request linked to the Keystore:
            descKSReq = sqlUtl.getDescendants(
                    ksReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descKSReq);
            Form keyStore = descKSReq.get(0);

            TestCase.assertEquals("Keystore", keyStore.getFormType());
            TestCase.assertEquals(this.lastKeystoreOrg, keyStore.getFieldValueAsString("Organisation"));
            TestCase.assertEquals("Expected one descendant. The Keystore!",1, descKSReq.size());
        }
    }

    @Test
    public void testHSMHostConfigRequest() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastKeystoreOrg, lastKeystoreAlias)) {
            this.testOrgAndKeystoreOnboardRequest();
        }

        String host = String.format("Host-%s", UUID.randomUUID().toString());
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             ConfigurationClient confClient = new ConfigurationClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testHSMHostConfigRequest)");
                return;
            }

            if (UtilGlobal.isBlank(this.lastKeystoreOrg, lastKeystoreAlias)) {
                TestCase.fail("Org. and Keystore not yet created!");
                return;
            }

            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Host Communication Keystore"));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("HSM Host Endpoint"));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("HSM Host"));

            PayloadPopulate pop = derClient.requestFullPayloadPopulate();

            //Update 3rd Part Lib:
            ThirdPartyLibrary _3rdPL = new ThirdPartyLibrary();
            _3rdPL.setDescription("Updated via Pericard module at "+new Date().toString()+"!");
            confClient.upsertThirdPartyLibrary(_3rdPL, true);

            // Host with entries:
            Form hsmHost = this.createHostWithEntriesAndExec(
                    derClient,
                    pop,
                    host,
                    this.lastKeystoreOrg,
                    this.lastKeystoreAlias
            );
            TestCase.assertNotNull(hsmHost);
            TestCase.assertNotNull(host, hsmHost.getFieldValueAsString("Alias"));
            this.lastHostAlias = host;

            // Ensure the host is created correctly:
            FluidItem hsmHostById = this.fluidItemByFormId(
                    derClient, hsmHost.getId(),
                    false// Include route fields.
            );
            TestCase.assertNotNull(hsmHostById);
            Form hsmHostForm = hsmHostById.getForm();
            TestCase.assertNotNull(hsmHostForm);
            TestCase.assertEquals(this.lastHostAlias, hsmHostForm.getFieldValueAsString("Alias"));
            TestCase.assertEquals(this.lastKeystoreOrg, hsmHostForm.getFieldValueAsString("Organisation"));
            TestCase.assertEquals("NotInFlow", hsmHostForm.getFlowState());
            TestCase.assertEquals("Open", hsmHostForm.getState());
            TestCase.assertNull(hsmHostForm.getCurrentUser());
            TestCase.assertNotNull(hsmHostForm.getFieldValueAsString("HSM Command Type"));
            TableField communicationKeystores = hsmHostForm.getFieldValueAsTableField("Host Communication Keystore Entries");
            int communicationKeystoreCount = communicationKeystores == null
                    || communicationKeystores.getTableRecords() == null
                    ? 0 : communicationKeystores.getTableRecords().size();
            TestCase.assertEquals(Boolean.getBoolean("fluid.test.pericard.hsm.loopbackSimulator") ? 0 : 1,
                    communicationKeystoreCount);
            TestCase.assertEquals(1, hsmHostForm.getFieldValueAsTableField("Host Endpoint Entries").getTableRecords().size());
        }
    }

    @Test
    public void testGenerateHSMZoneMasterKeyRequest() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastHostAlias)) {
            this.testHSMHostConfigRequest();
        }
        TestCase.assertNotNull("Expected 'Key Generation Host'!!!", this.lastHostAlias);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60)
        );
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGenerateHSMKeyRequest)");
                return;
            }

            this.formDefsToCleanup.add(fdc.getFormDefinitionByName("Zone Master Key"));
            
            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();
            
            FluidItem generateKeyRequest = generateHsmKeyRequestItem(
                    "AliasGenZMK",
                    UUID.randomUUID().toString(),
                    this.lastHostAlias,
                    "Zone Master Key"
            );

            List<Long> createdIdsGenHsmKeyReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> generateKeyRequest
            );
            TestCase.assertNotNull(createdIdsGenHsmKeyReq);
            TestCase.assertEquals(itemCount, createdIdsGenHsmKeyReq.size());

            FluidItem keyGenReqById = this.fluidItemByFormId(
                    derClient, createdIdsGenHsmKeyReq.get(0),
                    true// Include route fields.
            );
            TestCase.assertNotNull(keyGenReqById);
            Form keyGenReqForm = keyGenReqById.getForm();
            TestCase.assertNotNull(keyGenReqForm);
            TestCase.assertEquals(FluidItem.FlowState.WorkInProgress, keyGenReqById.getFlowState());
            TestCase.assertEquals("Generate HSM Key Request", keyGenReqForm.getFormType());
            TestCase.assertEquals("admin", keyGenReqForm.getFieldValueAsString("User Maker"));
            String keyAlias = keyGenReqForm.getFieldValueAsString("Alias");
            TestCase.assertNotNull(keyAlias);
            this.lastZmk = keyAlias;
            String keyReqType = "Zone Master Key";
            TestCase.assertNotNull(keyGenReqForm.getFieldValueAsString("Key Generation Host"));
            TestCase.assertEquals(keyReqType, keyGenReqForm.getFieldValueAsString("HSM Key Type or Usage"));
            TestCase.assertNotNull(keyGenReqForm.getFieldValueAsString("Key Purpose"));
            TestCase.assertEquals("Thales Key Block", keyGenReqForm.getFieldValueAsString("HSM Key Scheme"));
            TestCase.assertEquals("Triple Length DES Key", keyGenReqForm.getFieldValueAsString("HSM Key Algorithm"));
            TestCase.assertEquals("None (No Restrictions)", keyGenReqForm.getFieldValueAsString("HSM Key Mode of Use"));
            TestCase.assertEquals(1, keyGenReqForm.getFieldValueAsInt("HSM Key Version Number").intValue());
            TestCase.assertEquals("Exported in a Trusted Key Block", keyGenReqForm.getFieldValueAsString("HSM Key Exportability"));

            List<Form> descGenKeyReq = sqlUtl.getDescendants(
                    keyGenReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descGenKeyReq);
            TestCase.assertEquals("No Key Generation request yet!",0, descGenKeyReq.size());

            // Approve the Key Gen Request:
            createdIdsGenHsmKeyReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            FluidItem zmk = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, keyReqType);
            TestCase.assertNotNull(zmk);
            Form zmkForm = zmk.getForm();
            TestCase.assertNotNull(zmkForm);
            TestCase.assertEquals(keyReqType, zmkForm.getFormType());
            //Ensure the item is done being created.
            TestCase.assertEquals(FluidItem.FlowState.NotInFlow, zmk.getFlowState());
            TestCase.assertEquals("Open", zmkForm.getState());
            TestCase.assertEquals(FluidItem.FlowState.NotInFlow.name(), zmkForm.getFlowState());
            // HSM Invoked:
            TestCase.assertNotNull(zmkForm.getFieldValueAsString("Key Check Value"));
            TestCase.assertNotNull(zmkForm.getFieldValueAsString("HSM Key Block Cryptogram LMK MFK"));
            TestCase.assertEquals(this.lastHostAlias, zmkForm.getFieldValueAsString("Key Generation Host"));
            TestCase.assertEquals(this.lastKeystoreOrg, zmkForm.getFieldValueAsString("Organisation"));

            // Once approved, we have the request linked to the ZMK:
            descGenKeyReq = sqlUtl.getDescendants(
                    keyGenReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descGenKeyReq);
            TestCase.assertEquals("Expected one descendant. The Generated ZMK!",1, descGenKeyReq.size());
            TestCase.assertTrue(
                    "Expected ZEK to be active.",
                    descGenKeyReq.get(0).getFieldValueAsBoolean("Is Active")
            );
        }
    }

    @Test
    public void testGenerateKeyDEK() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastZmk)) {
            // We need a ZMK!
            this.testGenerateHSMZoneMasterKeyRequest();
        }
        TestCase.assertNotNull("Expected 'ZMK'!!!", this.lastZmk);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGenerateDataKeys)");
                return;
            }

            String keyReqType = "Data Encryption Key";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(keyReqType));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String keyUsage = "Data Encryption using DEK";
            FluidItem generateKeyRequest = generateHsmKeyRequestItem(
                    "AliasGenDEK",
                    UUID.randomUUID().toString(),
                    this.lastHostAlias,
                    keyUsage
            );

            List<Long> createdIdsGenHsmKeyReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> generateKeyRequest
            );
            TestCase.assertNotNull(createdIdsGenHsmKeyReq);
            TestCase.assertEquals(itemCount, createdIdsGenHsmKeyReq.size());

            FluidItem keyGenReqById = this.fluidItemByFormId(
                    derClient, createdIdsGenHsmKeyReq.get(0),
                    true// Include route fields.
            );
            Form genDEKReqForm = keyGenReqById.getForm();
            String keyAlias = genDEKReqForm.getFieldValueAsString("Alias");

            // Approve the Key Gen Request (Gen the DEK):
            createdIdsGenHsmKeyReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            // Wait for the DEK to be created:
            FluidItem dekItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, keyReqType);
            TestCase.assertNotNull(dekItm);
            Form dekForm = dekItm.getForm();
            TestCase.assertNotNull(dekForm);

            // HSM Invoked:
            TestCase.assertNotNull(dekForm.getFieldValueAsString("Key Check Value"));
            TestCase.assertNotNull(dekForm.getFieldValueAsString("HSM Key Block Cryptogram LMK MFK"));
            TestCase.assertEquals(this.lastHostAlias, dekForm.getFieldValueAsString("Key Generation Host"));
            TestCase.assertEquals(this.lastKeystoreOrg, dekForm.getFieldValueAsString("Organisation"));
            // Data Key has usage:
            TestCase.assertEquals(keyUsage, dekForm.getFieldValueAsString("HSM Key Type or Usage"));

            // Once approved, we have the request linked to the ZMK:
            List<Form> descGenKeyReq = sqlUtl.getDescendants(
                    genDEKReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descGenKeyReq);
            TestCase.assertEquals("Expected one descendant. The Generated DEK!",1, descGenKeyReq.size());
            Form dekFormFinal = descGenKeyReq.get(0);
            TestCase.assertTrue(
                    "Expected DEK to be active.",
                    dekFormFinal.getFieldValueAsBoolean("Is Active")
            );
            this.lastDek = dekFormFinal.getFieldValueAsString("Alias");
        }
    }

    @Test
    public void testGenerateHSMProtectedSoftwareDataKey() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastDek)) {
            // We need an HSM Data Key!
            this.testGenerateKeyDEK();
        }
        TestCase.assertNotNull("Expected 'HSM Data Key (DEK)'!!!", this.lastDek);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGenerateHSMProtectedSoftwareDataKey)");
                return;
            }

            String keyReqType = "Generate Software Data Encryption Key Request",
                    resultSoftKeyFrmType = "Software Data Encryption Key",
                    keyRecordFOrmType = "Software Data Key Version History";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(keyReqType));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(resultSoftKeyFrmType));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(keyRecordFOrmType));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String keyUsage = "Software DEK Protected under LMK";
            String identifier = UUID.randomUUID().toString();
            Form frm = new Form(keyReqType, new Date().toString()+ " "+identifier);
            String aliasToCreateForSdek = String.format("GenSoftDataKey-%s", identifier);
            frm.setFieldValue("Alias", aliasToCreateForSdek, Field.Type.Text);
            frm.setFieldValue("Data Encryption Key", new MultiChoice(this.lastDek), Field.Type.MultipleChoice);
            frm.setFieldValue("Key Purpose", String.format("Encrypting... Duh. ID: %s", identifier), Field.Type.ParagraphText);
            frm.setFieldValue("Software Key Cycle Interval", new MultiChoice("Weekly"), Field.Type.MultipleChoice);
            frm.setFieldValue("Software Key Type", new MultiChoice("AES 256 bits (32 bytes)"), Field.Type.MultipleChoice);
            frm.setFieldValue("Software Key Cipher Mode", new MultiChoice("GCM (Galois/Counter Mode)"), Field.Type.MultipleChoice);
            frm.setFieldValue("Encrypted Data Padding", new MultiChoice("PKCS5"), Field.Type.MultipleChoice);

            FluidItem generateSOftKeyRequest = new FluidItem(frm);

            List<Long> createdIdsGenHsmKeyReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> generateSOftKeyRequest
            );
            TestCase.assertNotNull(createdIdsGenHsmKeyReq);
            TestCase.assertEquals(itemCount, createdIdsGenHsmKeyReq.size());

            FluidItem keyGenReqById = this.fluidItemByFormId(
                    derClient, createdIdsGenHsmKeyReq.get(0),
                    true// Include route fields.
            );

            Form genDEKReqForm = keyGenReqById.getForm();
            String keyAlias = genDEKReqForm.getFieldValueAsString("Alias");

            // Approve the Gen Soft Key Request (Gen the SDEK):
            createdIdsGenHsmKeyReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            FluidItem dekItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, resultSoftKeyFrmType);
            TestCase.assertNotNull(dekItm);
            Form sdekForm = dekItm.getForm();
            TestCase.assertNotNull(sdekForm);
            TestCase.assertEquals("Software Data Encryption Key", sdekForm.getFormType());
            TestCase.assertEquals("Open", sdekForm.getState());
            TestCase.assertEquals("NotInFlow", sdekForm.getFlowState());
            TestCase.assertNull(sdekForm.getCurrentUser());
            TestCase.assertEquals(1, sdekForm.getFieldValueAsInt("Software Key Version").intValue());
            String sdekAlias = sdekForm.getFieldValueAsString("Alias");
            TestCase.assertEquals(aliasToCreateForSdek, sdekAlias);
            this.lastSdek = sdekAlias;
            TestCase.assertEquals(keyUsage, sdekForm.getFieldValueAsString("HSM Key Type or Usage"));
            TestCase.assertNotNull(sdekForm.getFieldValueAsString("Key Purpose"));
            TestCase.assertEquals(this.lastDek, sdekForm.getFieldValueAsString("Data Encryption Key"));
            TestCase.assertEquals("Weekly", sdekForm.getFieldValueAsString("Software Key Cycle Interval"));
            TestCase.assertEquals(frm.getFieldValueAsString("Software Key Type"), sdekForm.getFieldValueAsString("Software Key Type"));
            TestCase.assertEquals(frm.getFieldValueAsString("Software Key Cipher Mode"), sdekForm.getFieldValueAsString("Software Key Cipher Mode"));
            TestCase.assertEquals(frm.getFieldValueAsString("Encrypted Data Padding"), sdekForm.getFieldValueAsString("Encrypted Data Padding"));

            // HSM Invoked:
            TestCase.assertNotNull(sdekForm.getFieldValueAsString("Key Check Value"));
            TestCase.assertNotNull(sdekForm.getFieldValueAsString("Key Block Protection Key"));

            List<Form> tableRecords = this.tableRecords(derClient, dekItm.getForm(), null);
            TestCase.assertNotNull(tableRecords);
            TestCase.assertEquals(1, tableRecords.size());

            Form firstKey = tableRecords.get(0);
            TestCase.assertNotNull(firstKey.getTitle());
            TestCase.assertEquals(keyRecordFOrmType, firstKey.getFormType());
            TestCase.assertNotNull(firstKey.getFieldValueAsString("Key Check Value"));
            TestCase.assertEquals(1, firstKey.getFieldValueAsInt("Software Key Version").intValue());
            TestCase.assertNotNull(firstKey.getFieldValueAsString("Software Encrypted Key Block"));
        }
    }

    @Test
    public void testUsingSoftwareDataKeyHSMProtected() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastSdek)) {
            // We need an HSM Data Key!
            this.testGenerateHSMProtectedSoftwareDataKey();
        }
        TestCase.assertNotNull("Expected 'HSM Protected Data Key (SDEK)'!!!", this.lastSdek);

        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testUsingSoftwareDataKeyHSMProtected)");
                return;
            }

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            // Obtain Clear SDEK Key:
            Form frm = new Form("Software Data Encryption Key", new Date().toString());
            frm.setFieldValue("Alias", this.lastSdek, Field.Type.Text);

            // Obtain clear key (KBPK):
            CustomWebAction cwAct = this.execCustomAction(
                    derClient, payPop, new CustomWebAction(frm, "Obtain Cleartext Key")
            );
            Form execResultForm = cwAct.getForm();
            TestCase.assertNotNull(execResultForm);
            TestCase.assertNotNull(execResultForm.getTitle());
            TestCase.assertEquals(frm.getFormType(), execResultForm.getFormType());
            TestCase.assertNotNull(execResultForm.getFieldValueAsString("Cleartext Key"));

            // Obtain clear key for Key Version:
            frm.setFieldValue("Software Key Version", 1, Field.Type.Decimal);
            cwAct = this.execCustomAction(
                    derClient, payPop, new CustomWebAction(frm, "Obtain Cleartext Key")
            );
            execResultForm = cwAct.getForm();

            // TODO Encrypt
            frm.setFieldValue("Clear Payload",
                    BaseEncoding.base64().encode(new byte[] {0x0,0x1,0x2,0x3,0x4,0x5,0x6,0x7}), Field.Type.Text
            );
            frm.setFieldValue("Initialization Vector",
                    BaseEncoding.base16().encode(new byte[] {0x0,0x1,0x2,0x3,0x4,0x5,0x6,0x7}), Field.Type.Text
            );
            cwAct = this.execCustomAction(
                    derClient, payPop, new CustomWebAction(frm, "Software Protected Encrypt Data")
            );
            execResultForm = cwAct.getForm();

            // TODO Decrypt
            // TODO HMAC
        }
    }

    @Test
    public void testGenerateKeyBDK() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastZmk)) {
            // We need a ZMK!
            this.testGenerateHSMZoneMasterKeyRequest();
        }
        TestCase.assertNotNull("Expected 'ZMK'!!!", this.lastZmk);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGenerateKeyBDK)");
                return;
            }

            String keyReqType = "DUKPT Base Derivation Key";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(keyReqType));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String keyUsage = "DUKPT Base Derivation Key PIN";//DUKPT Base Derivation Key (BDK-1)
            FluidItem generateKeyRequest = generateHsmKeyRequestItem(
                    "AliasGenBDK",
                    UUID.randomUUID().toString(),
                    this.lastHostAlias,
                    keyUsage
            );
            // The terminal IPEK action uses the double-length TDES BDK-1 profile.
            generateKeyRequest.getForm().setFieldValue("HSM Key Algorithm",
                    new MultiChoice("Double Length DES Key"), Field.Type.MultipleChoice);
            generateKeyRequest.getForm().setFieldValue("HSM Key Mode of Use",
                    new MultiChoice("Derive Other Keys"), Field.Type.MultipleChoice);

            List<Long> createdIdsGenHsmKeyReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> generateKeyRequest
            );
            TestCase.assertNotNull(createdIdsGenHsmKeyReq);
            TestCase.assertEquals(itemCount, createdIdsGenHsmKeyReq.size());

            FluidItem keyGenReqById = this.fluidItemByFormId(
                    derClient, createdIdsGenHsmKeyReq.get(0),
                    true// Include route fields.
            );
            Form genBDKReqForm = keyGenReqById.getForm();
            String keyAlias = genBDKReqForm.getFieldValueAsString("Alias");

            // Approve the Key Gen Request (Gen the BDK):
            createdIdsGenHsmKeyReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            // Wait for the BDK to be created:
            FluidItem bdkItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, keyReqType);
            TestCase.assertNotNull(bdkItm);
            Form bdkForm = bdkItm.getForm();
            TestCase.assertNotNull(bdkForm);

            // HSM Invoked:
            TestCase.assertNotNull(bdkForm.getFieldValueAsString("Key Check Value"));
            TestCase.assertNotNull(bdkForm.getFieldValueAsString("HSM Key Block Cryptogram LMK MFK"));
            TestCase.assertEquals(this.lastHostAlias, bdkForm.getFieldValueAsString("Key Generation Host"));
            TestCase.assertEquals(this.lastKeystoreOrg, bdkForm.getFieldValueAsString("Organisation"));
            // Data Key has usage:
            TestCase.assertEquals(keyUsage, bdkForm.getFieldValueAsString("HSM Key Type or Usage"));

            // Once approved, we have the request linked to the BDK:
            List<Form> descGenKeyReq = sqlUtl.getDescendants(
                    genBDKReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descGenKeyReq);
            TestCase.assertEquals("Expected one descendant. The Generated BDK!",1, descGenKeyReq.size());
            Form bdkFormFinal = descGenKeyReq.get(0);
            TestCase.assertTrue(
                    "Expected BDK to be active.",
                    bdkFormFinal.getFieldValueAsBoolean("Is Active")
            );
            this.lastBdk = bdkFormFinal.getFieldValueAsString("Alias");
        }
    }

    @Test
    public void testGenerateAndImportPGP() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastDek)) {
            // We need an HSM Data Key!
            this.testGenerateKeyDEK();
        }
        TestCase.assertNotNull("Expected 'Data Key (DEK)'!!!", this.lastDek);

        String flowNameProv = "Cryptographic Key Provisioning";
        int itemCount = 1, threadCount = 1;
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGeneratePGP)");
                return;
            }

            String genPgpReq = "Generate PGP Keypair Request",
                    pgpKeypair = "PGP Keypair",
                    pgpSubkey = "PGP Subkey";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(genPgpReq));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(pgpKeypair));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(pgpSubkey));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Checker",
                    "Key Provisioning Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Processed Result",
                    "Key Provisioning Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String identifier = UUID.randomUUID().toString();
            Form frm = new Form(genPgpReq, new Date().toString()+ " "+identifier);
            String aliasToCreateForPgp = String.format("GenPGPKeypair-%s", identifier);
            frm.setFieldValue("Alias", aliasToCreateForPgp, Field.Type.Text);
            frm.setFieldValue("Organisation", new MultiChoice(this.lastKeystoreOrg), Field.Type.MultipleChoice);
            frm.setFieldValue("PGP Algorithm", new MultiChoice("RSA"), Field.Type.MultipleChoice);
            frm.setFieldValue("PGP Name", "Roger Waters", Field.Type.Text);
            frm.setFieldValue("PGP Email", "roger@floyd.org", Field.Type.Text);
            frm.setFieldValue("Data Encryption Key", new MultiChoice(this.lastDek), Field.Type.MultipleChoice);
            frm.setFieldValue("Publish Public Key", Boolean.TRUE, Field.Type.TrueFalse);

            FluidItem genPgpKeyReq = new FluidItem(frm);
            List<Long> createdIdsGenPgpReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameProv, viewCheckerGenKey,
                    () -> genPgpKeyReq
            );
            TestCase.assertNotNull(createdIdsGenPgpReq);
            TestCase.assertEquals(itemCount, createdIdsGenPgpReq.size());

            FluidItem keyGenReqById = this.fluidItemByFormId(
                    derClient, createdIdsGenPgpReq.get(0),
                    true// Include route fields.
            );

            Form genPgpReqForm = keyGenReqById.getForm();
            String keyAlias = genPgpReqForm.getFieldValueAsString("Alias");

            // Approve the Gen Soft Key Request (Gen the SDEK):
            createdIdsGenPgpReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            FluidItem pgpItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, "PGP Keypair");
            TestCase.assertNotNull(pgpItm);
            Form pgpForm = pgpItm.getForm();
            TestCase.assertNotNull(pgpForm);
            TestCase.assertEquals("PGP Keypair", pgpForm.getFormType());
            TestCase.assertEquals("Open", pgpForm.getState());
            TestCase.assertEquals("NotInFlow", pgpForm.getFlowState());
            TestCase.assertNull(pgpForm.getCurrentUser());
            String pgpAlias = pgpForm.getFieldValueAsString("Alias");
            TestCase.assertEquals(aliasToCreateForPgp, pgpAlias);
            this.lastPgpKeypair = pgpAlias;

            TestCase.assertTrue(pgpForm.getFieldValueAsBoolean("Is Active"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("Alias").startsWith("GenPGPKeypair-"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("Organisation").startsWith("OrgName-"));
            TestCase.assertEquals("RSA", pgpForm.getFieldValueAsString("PGP Algorithm"));
            TestCase.assertEquals("Roger Waters", pgpForm.getFieldValueAsString("PGP Name"));
            TestCase.assertEquals("roger@floyd.org", pgpForm.getFieldValueAsString("PGP Email"));
            // PGP Key Created:
            TestCase.assertEquals("Roger Waters <roger@floyd.org>", pgpForm.getFieldValueAsString("PGP User ID"));
            TestCase.assertNotNull(pgpForm.getFieldValueAsString("PGP Key ID"));
            TestCase.assertNotNull(pgpForm.getFieldValueAsString("PGP Fingerprint"));
            TestCase.assertEquals(4096, pgpForm.getFieldValueAsInt("PGP Bit Strength").intValue());
            this.receiverPgpPublicKey = pgpForm.getFieldValueAsString("PGP Public Key Armored");
            TestCase.assertTrue(this.receiverPgpPublicKey.startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("PGP Secret Key Armored").startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----"));

            List<Form> tableRecords = this.tableRecords(derClient, pgpItm.getForm(), null);
            TestCase.assertNotNull(tableRecords);
            TestCase.assertEquals(4, tableRecords.size());

            tableRecords.forEach(subItm -> {
                TestCase.assertNotNull(subItm.getTitle());
                TestCase.assertEquals(pgpSubkey, subItm.getFormType());

                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Key ID"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Fingerprint"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Master Key"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Signing Key"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Encryption Key"));
                // TODO @kb, the multi choice is empty (not set / empty string <"">)
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Key Type"));
            });
        }
    }

    @Test
    public void testImportAndTrustPGPPublicKey() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastDek)) {
            // We need an HSM Data Key!
            this.testGenerateKeyDEK();
        }
        TestCase.assertNotNull("Expected 'Data Key (DEK)'!!!", this.lastDek);

        String flowNameProv = "Cryptographic Key Provisioning";
        int itemCount = 1, threadCount = 1;
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testImportAndTrustPGPPublicKey)");
                return;
            }

            String importPgpKeyReq = "PGP Public Key Import Request",
                    pgpTrustPub = "PGP Trusted Public Key",
                    pgpSubkey = "PGP Subkey";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(importPgpKeyReq));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(pgpTrustPub));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(pgpSubkey));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Checker",
                    "Key Provisioning Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Processed Result",
                    "Key Provisioning Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String identifier = UUID.randomUUID().toString();
            Form frm = new Form(importPgpKeyReq, new Date().toString()+ " "+identifier);
            String aliasToCreateForPgp = String.format("ImportPGPPubKey-%s", identifier);
            frm.setFieldValue("Alias", aliasToCreateForPgp, Field.Type.Text);
            frm.setFieldValue("Organisation", new MultiChoice(this.lastKeystoreOrg), Field.Type.MultipleChoice);

            this.senderPasswordForPgpKP = null;

            //TODO Need to test with a password in the test case:::
            //TODO this.senderPasswordForPgpKP = "zool".toCharArray();
            String pgpPubArmored = null;
            try {
                this.senderPgpKey = PGPUtil.generateKeyPair(
                        PGPUtil.KeyType.RSA,
                        "Peter Pan <peter.pan@neverland.com>",
                        this.senderPasswordForPgpKP
                );
                TestCase.assertNotNull("No keypair generated!", this.senderPgpKey);
                TestCase.assertNotNull("No public key!", this.senderPgpKey.getPublicKeyRing());
                pgpPubArmored = PGPUtil.armor(this.senderPgpKey.getPublicKeyRing());
            } catch (PGPException e) {
                TestCase.fail("PGP-Err: Failed to generate PGP Keypair: "+e.getMessage());
            } catch (GeneralSecurityException e) {
                TestCase.fail("GenSec-Err: Failed to generate PGP Keypair: "+e.getMessage());
            } catch (IOException e) {
                TestCase.fail("IO-Err: Failed to generate PGP Keypair: "+e.getMessage());
            }
            frm.setFieldValue("PGP Public Key Armored", pgpPubArmored, Field.Type.ParagraphText);

            FluidItem genPgpKeyReq = new FluidItem(frm);
            List<Long> createdIdsImportPgpReq = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameProv, viewCheckerGenKey,
                    () -> genPgpKeyReq
            );
            TestCase.assertNotNull(createdIdsImportPgpReq);
            TestCase.assertEquals(itemCount, createdIdsImportPgpReq.size());

            FluidItem keyImportReqById = this.fluidItemByFormId(
                    derClient, createdIdsImportPgpReq.get(0),
                    true// Include route fields.
            );

            Form importPgpReqForm = keyImportReqById.getForm();
            String keyAlias = importPgpReqForm.getFieldValueAsString("Alias");
            TestCase.assertNotNull(importPgpReqForm);
            TestCase.assertEquals(importPgpKeyReq, importPgpReqForm.getFormType());
            TestCase.assertEquals("Open", importPgpReqForm.getState());
            TestCase.assertEquals("WorkInProgress", importPgpReqForm.getFlowState());

            TestCase.assertNotNull(keyAlias);
            TestCase.assertNotNull(importPgpReqForm.getFieldValueAsString("User Maker"));
            TestCase.assertEquals(this.lastKeystoreOrg, importPgpReqForm.getFieldValueAsString("Organisation"));
            TestCase.assertEquals("RSA", importPgpReqForm.getFieldValueAsString("PGP Algorithm"));
            TestCase.assertNotNull(importPgpReqForm.getFieldValueAsString("PGP Key ID"));
            TestCase.assertNotNull(importPgpReqForm.getFieldValueAsString("PGP Public Key Armored"));
            TableField pubReqPubFields = importPgpReqForm.getFieldValueAsTableField("PGP Subkeys");
            TestCase.assertNotNull(pubReqPubFields);
            TestCase.assertEquals("Expected 2 Pub Keys from keyring.", 2, pubReqPubFields.getTableRecords().size());

            // Approve the PGP Public Key:
            createdIdsImportPgpReq.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey);
            });

            FluidItem pgpItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, pgpTrustPub);
            TestCase.assertNotNull(pgpItm);
            Form pgpForm = pgpItm.getForm();
            TestCase.assertNotNull(pgpForm);
            TestCase.assertEquals(pgpTrustPub, pgpForm.getFormType());
            TestCase.assertEquals("Open", pgpForm.getState());
            TestCase.assertEquals("NotInFlow", pgpForm.getFlowState());
            TestCase.assertNull(pgpForm.getCurrentUser());
            String pgpAlias = pgpForm.getFieldValueAsString("Alias");
            TestCase.assertEquals(aliasToCreateForPgp, pgpAlias);
            this.lastPgpPublicKey = pgpAlias;

            TestCase.assertTrue(pgpForm.getFieldValueAsBoolean("Is Active"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("Alias").startsWith("ImportPGPPubKey-"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("Organisation").startsWith("OrgName-"));
            TestCase.assertEquals("RSA", pgpForm.getFieldValueAsString("PGP Algorithm"));
            TestCase.assertEquals("Peter Pan", pgpForm.getFieldValueAsString("PGP Name"));
            TestCase.assertEquals("peter.pan@neverland.com", pgpForm.getFieldValueAsString("PGP Email"));
            // PGP Key Created:
            TestCase.assertEquals("Peter Pan <peter.pan@neverland.com>", pgpForm.getFieldValueAsString("PGP User ID"));
            TestCase.assertNotNull(pgpForm.getFieldValueAsString("PGP Key ID"));
            TestCase.assertTrue(pgpForm.getFieldValueAsString("PGP Public Key Armored").startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----"));

            List<Form> tableRecords = this.tableRecords(derClient, pgpForm, null);
            TestCase.assertNotNull(tableRecords);
            TestCase.assertEquals(2, tableRecords.size());

            tableRecords.forEach(subItm -> {
                TestCase.assertNotNull(subItm.getTitle());
                TestCase.assertEquals(pgpSubkey, subItm.getFormType());

                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Key ID"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Fingerprint"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Master Key"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Signing Key"));
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Is Encryption Key"));
                // TODO @kb, the multi choice is empty (not set / empty string <"">)
                TestCase.assertNotNull(subItm.getFieldValueAsString("PGP Key Type"));
            });
        }
    }

    @Test
    public void testImportTerminalMasterKeyUnderZoneMasterKeyUsingPGP() {
        runTerminalMasterKeyImport(true);
    }

    private void runTerminalMasterKeyImport(boolean encrypted) {
        if (this.isConnectionInValid) return;
        this.lastImportedTerminalIds.clear();

        if (UtilGlobal.isBlank(this.lastZmk)) {
            // 1. We need a BDK
            this.testGenerateHSMZoneMasterKeyRequest();
        }
        if (UtilGlobal.isBlank(this.lastPgpKeypair)) {
            // 2. We need a PGP Keypair
            this.testGenerateAndImportPGP();
        }
        if (UtilGlobal.isBlank(this.lastPgpPublicKey)) {
            // 3. We need a PGP Public Key
            this.testImportAndTrustPGPPublicKey();
        }

        TestCase.assertNotNull("Expected 'ZMK'!!!", this.lastZmk);
        TestCase.assertNotNull("Expected 'PGP Keypair'!!!", this.lastPgpKeypair);
        TestCase.assertNotNull("Expected 'PGP Public Key'!!!", this.lastPgpPublicKey);

        int itemCount = 1, threadCount = 1;
        String flowNameContIngest = "Content Ingestion", flowNameProv = "Cryptographic Key Provisioning";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testImportTerminalMasterKeyUnderZoneMasterKeyUsingPGP)");
                return;
            }

            String formDefTMKImportReq = "Import Terminal Master Keys Request",
                    formDefPOSTerminal = "POS Terminal",
                    formDefTMKUnderZMKImport = "TMK Under ZMK Import";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(formDefTMKImportReq));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(formDefPOSTerminal));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(formDefTMKUnderZMKImport));

            PGPPublicKeyRing pub = PGPUtil.publicKeyRingFromArmor(this.receiverPgpPublicKey);
            String receiverUserId = pub.getPublicKey().getUserIDs().next();
            TestCase.assertEquals("Roger Waters <roger@floyd.org>", receiverUserId);

            String senderUserId = this.senderPgpKey.getPublicKeyRing().getPublicKey().getUserIDs().next();
            TestCase.assertEquals("Peter Pan <peter.pan@neverland.com>", senderUserId);

            byte[] rawDataToEncAndSign = this.generateCSVTMK();
            byte[] encryptedAndSigned = PGPUtil.encryptAndSign(
                    rawDataToEncAndSign,
                    pub,
                    this.senderPgpKey.getOpenPGPKey(),
                    this.senderPasswordForPgpKP
            );
            String asciiArmored = PGPUtil.armorMessage(encryptedAndSigned);

            String emailType = "Email";
            JobView viewProcResultContIngest = flowStepClient.getStandardJobViewBy(
                    flowNameContIngest,
                    "Content Ingestion Processed Result",
                    "Content Ingestion Processed Result"
            );

            // Refresh payload populate for the HSM key req:
            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            String identifier = UUID.randomUUID().toString();
            Form frmEmail = new Form(emailType, new Date().toString()+ " "+identifier);
            frmEmail.setFieldValue("Email From Address", "peter.pan@neverland.com", Field.Type.Text);
            frmEmail.setFieldValue("Email To Address", "roger@floyd.org", Field.Type.Text);
            frmEmail.setFieldValue("Email Subject", "Test Email Subject", Field.Type.Text);
            frmEmail.setFieldValue("Email Sent Date", new Date(), Field.Type.DateTime);
            frmEmail.setFieldValue("Email Received Date", new Date(), Field.Type.DateTime);
            frmEmail.setFieldValue("Email Unique Identifier", Math.random(), Field.Type.Decimal);

            FluidItem tmksEmail = new FluidItem(frmEmail);
            tmksEmail.setAttachments(UtilGlobal.toListSafe(
                    encrypted
                            ? new Attachment(asciiArmored.getBytes(java.nio.charset.StandardCharsets.UTF_8), "tmk_content.csv.enc", "text/csv")
                            : new Attachment(rawDataToEncAndSign, "tmk_content.csv", "text/csv")
            ));
            // 1. TMK REQ CREATED FROM EMAIL CONTENT:
            List<Long> createdIdsTmkImport = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameContIngest, viewProcResultContIngest,
                    () -> tmksEmail
            );
            TestCase.assertNotNull(createdIdsTmkImport);
            TestCase.assertEquals(itemCount, createdIdsTmkImport.size());

            FluidItem emailReqById = this.fluidItemByFormId(
                    derClient, createdIdsTmkImport.get(0),
                    true// Include route fields.
            );
            Form emailFormCreated = emailReqById.getForm();

            TestCase.assertEquals("Email", emailFormCreated.getFormType());
            // The parent email can finish before the child has parsed its CSV and reached maker review.
            int cntRecords = 2;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            List<Form> descImportTMKReqs;
            FluidItem tmkImpReqByIdForRecords = null;
            String lastState = "child not created";
            boolean ready = false;
            do {
                descImportTMKReqs = sqlUtl.getDescendants(emailFormCreated, true, true, true);
                if (descImportTMKReqs != null && !descImportTMKReqs.isEmpty()) {
                    TestCase.assertEquals("Expected one '" + formDefTMKImportReq + "'", 1, descImportTMKReqs.size());
                    Form child = descImportTMKReqs.get(0);
                    TestCase.assertEquals(formDefTMKImportReq, child.getFormType());
                    derClient.requestFullPayloadPopulate();
                    tmkImpReqByIdForRecords = this.fluidItemByFormId(derClient, child.getId(), true);
                    Form current = tmkImpReqByIdForRecords.getForm();
                    TableField entries = current.getFieldValueAsTableField("Import Terminal Master Key Request Entries");
                    int recordCount = entries == null || entries.getTableRecords() == null
                            ? 0 : entries.getTableRecords().size();
                    lastState = "formId=" + child.getId() + ", step=" + tmkImpReqByIdForRecords.getStep()
                            + ", flowState=" + tmkImpReqByIdForRecords.getFlowState()
                            + ", state=" + current.getState() + ", records=" + recordCount;
                    ready = tmkImpReqByIdForRecords.getFlowState() == FluidItem.FlowState.WorkInProgress
                            && "Key Provisioning Maker".equals(tmkImpReqByIdForRecords.getStep())
                            && "Open".equals(current.getState())
                            && Integer.valueOf(cntRecords).equals(current.getFieldValueAsInt("Number of Unique Records"))
                            && recordCount == cntRecords;
                    if (ready) break;
                }
                if (System.nanoTime() >= deadline) break;
                sleepForSeconds(1);
            } while (System.nanoTime() < deadline);
            TestCase.assertTrue("Timed out after 60s waiting for TMK maker review. Last state: " + lastState, ready);

            // Assert against the refreshed child, not the earlier descendant snapshot.
            Form descImportTMKReqForm = tmkImpReqByIdForRecords.getForm();
            Form tmkImpReqByIdReqForm = descImportTMKReqForm;
            TableField tblTmks = descImportTMKReqForm.getFieldValueAsTableField("Import Terminal Master Key Request Entries");
            TestCase.assertNotNull(tblTmks);
            TestCase.assertNotNull(tblTmks.getTableRecords());
            // The item response contains row references; fetch their field values explicitly.
            List<Form> tblRecords = this.tableRecords(derClient, descImportTMKReqForm, null);
            TestCase.assertNotNull("Expected populated TMK table records", tblRecords);
            TestCase.assertEquals(cntRecords, tblRecords.size());
            tblRecords.forEach(tblRcrd -> {
                TestCase.assertNotNull("Missing KCV on TMK row " + tblRcrd.getId(),
                        tblRcrd.getFieldValueAsString("Key Check Value"));
                TestCase.assertNotNull("Missing serial number on TMK row " + tblRcrd.getId(),
                        tblRcrd.getFieldValueAsString("Terminal Serial Number"));
                TestCase.assertNotNull("Missing wrapped key on TMK row " + tblRcrd.getId(),
                        tblRcrd.getFieldValueAsString("Key Under ZMK"));
            });

            JobView viewMakerKeyProv = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Maker",
                    "Key Provisioning Maker"
            );
            JobView viewCheckerKeyProv = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Checker",
                    "Key Provisioning Checker"
            );

            // 3. SET THE REQUIRED TMK IMPORT FIELDS AS MAKER:
            this.modifyAsMakerAndSendOnFormId(
                    derClient, uc, fcc, tmkImpReqByIdReqForm.getId(), viewMakerKeyProv, viewCheckerKeyProv,
                    // Fields:
                    new Field("Organisation", new MultiChoice(this.lastKeystoreOrg), Field.Type.MultipleChoice),
                    new Field("Zone Master Key", new MultiChoice(this.lastZmk), Field.Type.MultipleChoice),
                    new Field("Device Manufacturer", new MultiChoice("Dev"), Field.Type.MultipleChoice),
                    new Field("Device Model", new MultiChoice("Model"), Field.Type.MultipleChoice)
            );

            JobView viewProcResultKeyProv = flowStepClient.getStandardJobViewBy(
                    flowNameProv,
                    "Key Provisioning Processed Result",
                    "Key Provisioning Processed Result"
            );
            sleepForSeconds(1);

            tmkImpReqByIdForRecords = this.fluidItemByFormId(
                    derClient, descImportTMKReqForm.getId(),
                    true// Include route fields.
            );
            TestCase.assertNotNull(tmkImpReqByIdForRecords);
            tmkImpReqByIdReqForm = tmkImpReqByIdForRecords.getForm();
            TestCase.assertNotNull(tmkImpReqByIdReqForm);
            TestCase.assertNotNull(tmkImpReqByIdReqForm.getFieldValueAsString("Organisation"));
            TestCase.assertNotNull(tmkImpReqByIdReqForm.getFieldValueAsString("Zone Master Key"));
            TestCase.assertNotNull(tmkImpReqByIdReqForm.getFieldValueAsString("Device Manufacturer"));
            TestCase.assertNotNull(tmkImpReqByIdReqForm.getFieldValueAsString("Device Model"));

            // Approve the TMK Import Request as Checker:
            sleepForSeconds(2);
            descImportTMKReqs.forEach(id -> {
                this.approveFormId(derClient, uc, fcc, id.getId(), viewCheckerKeyProv, viewProcResultKeyProv);
            });

            // 4. WAIT FOR POS TERMINALS TO BE CREATED.
            sleepForSeconds(5);

            List<Form> descTerminalDevices = sqlUtl.getDescendants(
                    tmkImpReqByIdReqForm,
                    true,
                    true,
                    true
            );
            TestCase.assertNotNull(descTerminalDevices);
            //TODO Could be 2 if TMK still exists from a previous run.
            log.info("Number of POS Terminal Devices created: "+descTerminalDevices.size());
            TestCase.assertTrue(descTerminalDevices.size() == 2 || descTerminalDevices.size() == 4);

            // Ensure the TMK under LMK is set:
            // HSM Invoked:
            AtomicBoolean hsmInvoked = new AtomicBoolean(false);
            descTerminalDevices.stream()
                    .filter(itm -> "POS Terminal".equals(itm.getFormType()))
                    .forEach(itm -> {
                        log.info("POS Terminal Device created: "+itm.getFormType());

                        TestCase.assertNotNull(itm.getFieldValueAsString("Terminal Serial Number"));
                        TestCase.assertTrue(itm.getFieldValueAsBoolean("Is Active"));
                        TestCase.assertNotNull(itm.getFieldValueAsString("Organisation"));
                        TestCase.assertNotNull(itm.getFieldValueAsString("Device Manufacturer"));
                        TestCase.assertNotNull(itm.getFieldValueAsString("Device Model"));
                        this.lastImportedTerminalIds.add(itm.getId());
                        TableField tblFieldTmkEntries = itm.getFieldValueAsTableField("TMK Entries");
                        TestCase.assertNotNull(tblFieldTmkEntries);
                        TestCase.assertNotNull(tblFieldTmkEntries.getTableRecords());
                        tblFieldTmkEntries.getTableRecords().forEach(itmTmk -> {
                            TestCase.assertNotNull(itmTmk.getFieldValueAsString("Key Check Value"));
                            TestCase.assertNotNull(itmTmk.getFieldValueAsString("Key Under ZMK"));
                            TestCase.assertNotNull(itmTmk.getFieldValueAsString("Key Under LMK"));

                            hsmInvoked.set(true);
                        });
                    });
            TestCase.assertTrue("HSM not Invoked! Expected TMK under LMK to be set!", hsmInvoked.get());

            // TODO Need to test for duplicates, ensure that it is processed.

        } catch (IOException | PGPException err) {
            err.printStackTrace();
            TestCase.fail("IO-Err: "+err.getMessage());
        }
    }

    private byte[] generateCSVTMK() {
        String content =
                "'Serial No', 'TMK Under ZMK', 'KCV'\n" +
                "'SN" + java.util.UUID.randomUUID() + "'    , 'U11111111111111111111111111111111'        , 'AABBCC'\n"+
                "'SN" + java.util.UUID.randomUUID() + "'    , 'U22222222222222222222222222222222'        , '112233'";
        return content.getBytes();
    }

    //TODO 1. import TMK

    //TODO 2.1. Gen BDK-1
    //TODO 2.2. Gen BDK-2
            /*
             Alias
             KCV
             Key Set Identifier (KSI): [303950] (6)
             */

    //TODO 3. Gen PGP
    //TODO 4. Add PGP for Organization

    //TODO 5. TMK Import

    /*

.
A Key Set Identifier and Device ID for deriving the Initial Key. Right justified and
padded with 'F's. (NOTE: there is no Transaction Counter, as there would be with
a KSN sent in transaction data from a terminal.)
For a 3DES BDK except BDK5, the KSN is 15 H.
Example: For a KSI + DID of 303950 + 12342468 (14 hex characters), the KSN field would be "F30395012342468".
The last hex character (8) must be even.

For an AES BDK and a 3DES BDK5, the KSN is 16 H.
AES Example: For BDK ID + DID of 30395059 + 12345678 (16 hex characters),
the KSN field would be 3039505912345678. There is no need for the last
character to be even.
     */

    /*
    |---> POS Terminal:
           - Serial No
           - Device ID (DID): 12342468              (Later during RKI)
           - Manufacturer
           - Model
                ------------------
                |---> IPEK/IKEY                          (Later during RKI)
                        - Key under TMK
                        - Key under LMK
                        - TMK KCV (if more, we know which one imported it)
                        - KCV
                        - IPEK Purpose (PIN / SRED)
                        - BDK Alias (we will get the KSI (Key Set Identifier/KSI) from this)
                        - Device ID/DID
                        - The KSN would be KSI+DID with F left-padded: F30395012342468
                ------------------
                |---> TMK
                        - Key under ZMK (TR-31/TR-34)
                        - ZMK Alias (set on CSV import/load)
                        - Key under LMK
                        - KCV (same for both)
        Actions |====>>>
                -> Translate PIN -> (Manufacturer/Model/ Serial/PAN/PinBlock/PinBlockFormat)
                -> DUKPT Decrypt -> (Manufacturer/Model/ Serial+Counter)
                -> DUKPT Encrypt -> (Manufacturer/Model/ Serial+Counter)
     */

    @Test
    public void testImportKeyTMKs() {
        runTerminalMasterKeyImport(false);
    }

    /** Exercises the registered action and checks persisted table rows through a separate read. */
    @Test
    public void testGenerateDukptKeyAndExportUnderTmkPersistsTerminalEntry() {
        if (this.isConnectionInValid) return;

        this.testGenerateKeyBDK();
        this.runTerminalMasterKeyImport(false);
        TestCase.assertEquals("Expected two imported terminal fixtures", 2, this.lastImportedTerminalIds.size());

        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL, ADMIN_SERVICE_TICKET_HEX, TimeUnit.SECONDS.toMillis(60));
             FormContainerClient forms = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient definitions = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient queries = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET)) {
            Long ipekDefinitionId = definitions.getFormDefinitionByName("IPEK Entry under TMK").getId();
            TestCase.assertNotNull("The Pericard migration must install the TMK IPEK definition", ipekDefinitionId);
            Long tmkDefinitionId = definitions.getFormDefinitionByName("TMK Entry").getId();
            Long terminalId = this.lastImportedTerminalIds.get(0);
            Form terminal = forms.getFormContainerById(terminalId);
            List<Form> tmks = this.tableRecords(derClient, terminal, tmkDefinitionId);
            TestCase.assertEquals("Expected one imported TMK on the terminal", 1, tmks.size());
            Form tmk = tmks.get(0);
            Form otherTerminal = forms.getFormContainerById(this.lastImportedTerminalIds.get(1));
            Form otherTerminalTmk = this.tableRecords(derClient, otherTerminal, tmkDefinitionId).get(0);

            List<FluidItem> bdks = formsByAliasAndType(queries, this.lastBdk, "DUKPT Base Derivation Key");
            TestCase.assertEquals("Expected one BDK fixture", 1, bdks.size());
            Long bdkId = bdks.get(0).getForm().getId();
            // Fix the derivation identifiers so the resulting initial KSN has an independent expectation.
            Form bdk = updateFixtureFields(forms, bdkId,
                    new Field("Key Set Identifier", "303950", Field.Type.Text));
            terminal = updateFixtureFields(forms, terminalId,
                    new Field("Device ID", "12342468", Field.Type.Text),
                    new Field("IPEK Purpose", new MultiChoice("PIN"), Field.Type.MultipleChoice),
                    new Field("BDK Alias", new MultiChoice(), Field.Type.MultipleChoice),
                    new Field("TMK Entry ID", tmk.getId(), Field.Type.Decimal));

            // A missing BDK must fail without leaving a partial IPEK row behind.
            assertIpekSelection(terminal, null, tmk.getId());
            assertIpekActionRejected(derClient, terminal, "BDK Alias is required");
            TestCase.assertTrue(ipekEntries(derClient, terminal, ipekDefinitionId).isEmpty());

            // A valid key from a different terminal must never be accepted as this terminal's TMK.
            terminal = updateFixtureFields(forms, terminalId,
                    new Field("BDK Alias", new MultiChoice(this.lastBdk), Field.Type.MultipleChoice),
                    new Field("TMK Entry ID", otherTerminalTmk.getId(), Field.Type.Decimal));
            assertIpekSelection(terminal, this.lastBdk, otherTerminalTmk.getId());
            assertIpekActionRejected(derClient, terminal,
                    "Selected TMK Entry ID does not identify an imported TMK on this POS Terminal");
            TestCase.assertTrue(ipekEntries(derClient, terminal, ipekDefinitionId).isEmpty());

            terminal = updateFixtureFields(forms, terminalId,
                    new Field("TMK Entry ID", tmk.getId(), Field.Type.Decimal));
            assertIpekSelection(terminal, this.lastBdk, tmk.getId());
            bdk = forms.getFormContainerById(bdkId);
            TestCase.assertEquals("The persisted BDK derivation identifier must survive fixture updates",
                    "303950", bdk.getFieldValueAsString("Key Set Identifier"));
            CustomWebAction result = this.execCustomAction(derClient, derClient.requestFullPayloadPopulate(),
                    new CustomWebAction(terminal, "Generate DUKPT Key and Export Under TMK"));
            TestCase.assertNotNull(result);
            TestCase.assertNotNull(result.getForm());
            TestCase.assertEquals(terminalId, result.getForm().getId());

            // Do not save the action response: the action itself must have persisted the new child.
            Form reloadedTerminal = forms.getFormContainerById(terminalId);
            List<Form> entries = ipekEntries(derClient, reloadedTerminal, ipekDefinitionId);
            TestCase.assertEquals("The web action must persist exactly one IPEK entry", 1, entries.size());
            Form ipek = forms.getFormContainerById(entries.get(0).getId());
            TestCase.assertEquals("IPEK Entry under TMK", ipek.getFormType());
            TestCase.assertEquals(this.lastBdk, ipek.getFieldValueAsString("BDK Alias"));
            TestCase.assertEquals(bdkId, ipek.getFieldValueAsLong("BDK Form ID"));
            TestCase.assertEquals("PIN", ipek.getFieldValueAsString("IPEK Purpose"));
            TestCase.assertEquals("12342468", ipek.getFieldValueAsString("Device ID"));
            TestCase.assertEquals("F30395012342468", ipek.getFieldValueAsString("Initial Key Serial Number"));
            TestCase.assertEquals(tmk.getId(), ipek.getFieldValueAsLong("TMK Entry ID"));
            TestCase.assertEquals(tmk.getFieldValueAsString("Key Check Value"),
                    ipek.getFieldValueAsString("TMK Key Check Value"));
            TestCase.assertEquals("TDES", ipek.getFieldValueAsString("DUKPT Algorithm"));
            TestCase.assertEquals("Generated", ipek.getFieldValueAsString("Provisioning Status"));
            TestCase.assertEquals(this.lastHostAlias, ipek.getFieldValueAsString("Key Generation Host"));
            TestCase.assertEquals(bdk.getFieldValueAsString("LMK Mode"), ipek.getFieldValueAsString("LMK Mode"));
            TestCase.assertEquals(bdk.getFieldValueAsString("LMK Identifier"),
                    ipek.getFieldValueAsString("LMK Identifier"));
            TestCase.assertTrue("Missing LMK-protected IPEK", UtilGlobal.isNotBlank(ipek.getFieldValueAsString("Key Under LMK")));
            TestCase.assertTrue("Missing TMK-protected IPEK", UtilGlobal.isNotBlank(ipek.getFieldValueAsString("Key Under TMK")));
            TestCase.assertTrue("Missing IPEK check value", UtilGlobal.isNotBlank(ipek.getFieldValueAsString("Key Check Value")));
            TestCase.assertEquals(Field.Type.TextEncrypted, ipek.getField("Key Under LMK").getTypeAsEnum());
            TestCase.assertEquals(Field.Type.TextEncrypted, ipek.getField("Key Under TMK").getTypeAsEnum());
            for (String rsaField : new String[]{"Encrypted IPEK", "IPEK Signature", "IPEK Initialization Value", "IPEK Export Method"}) {
                TestCase.assertNull("TMK entries must not include RSA/export-method fields", ipek.getField(rsaField));
            }
            TableField linkedEntries = reloadedTerminal.getFieldValueAsTableField("IPEK Entries under TMK");
            TestCase.assertNotNull("The IPEK must be linked through the terminal's dedicated table", linkedEntries);
            TestCase.assertNotNull(linkedEntries.getTableRecords());
            TestCase.assertTrue(linkedEntries.getTableRecords().stream().anyMatch(row -> ipek.getId().equals(row.getId())));
            TestCase.assertEquals("IPEK generation must retain the existing TMK", 1,
                    this.tableRecords(derClient, reloadedTerminal, tmkDefinitionId).size());
            TestCase.assertTrue("The other terminal must not acquire an IPEK entry",
                    ipekEntries(derClient, otherTerminal, ipekDefinitionId).isEmpty());
        }
    }

    private void assertIpekActionRejected(WebSocketASNDERClient derClient, Form terminal, String expectedMessage) {
        try {
            this.execCustomAction(derClient, derClient.requestFullPayloadPopulate(),
                    new CustomWebAction(terminal, "Generate DUKPT Key and Export Under TMK"));
            TestCase.fail("Expected IPEK validation failure: " + expectedMessage);
        } catch (FluidClientException expected) {
            TestCase.assertTrue("Expected validation reason '" + expectedMessage + "', received: " + expected.getMessage(),
                    expected.getMessage() != null && expected.getMessage().contains(expectedMessage));
        }
    }

    private List<Form> ipekEntries(WebSocketASNDERClient derClient, Form terminal, Long definitionId) {
        try {
            List<Form> entries = this.tableRecords(derClient, terminal, definitionId);
            return entries == null ? java.util.Collections.emptyList() : entries;
        } catch (FluidClientException error) {
            if (error.getErrorCode() != NO_RESULT) throw error;
            return java.util.Collections.emptyList();
        }
    }

    private static void assertIpekSelection(Form terminal, String bdkAlias, Long tmkEntryId) {
        if (bdkAlias == null) {
            TestCase.assertTrue("The missing-BDK case must have no selected BDK",
                    UtilGlobal.isBlank(terminal.getFieldValueAsString("BDK Alias")));
        } else {
            TestCase.assertEquals("The selected BDK must be persisted before invoking the web action",
                    bdkAlias, terminal.getFieldValueAsString("BDK Alias"));
        }
        TestCase.assertEquals("IPEK Purpose must survive fixture updates",
                "PIN", terminal.getFieldValueAsString("IPEK Purpose"));
        TestCase.assertEquals("Device ID must survive fixture updates",
                "12342468", terminal.getFieldValueAsString("Device ID"));
        TestCase.assertEquals("The selected TMK entry must be persisted before invoking the web action",
                tmkEntryId, terminal.getFieldValueAsLong("TMK Entry ID"));
    }

    private static Form updateFixtureFields(FormContainerClient forms, Long formId, Field... fields) {
        Form reference = new Form(formId);
        forms.lockFormContainer(reference, null);
        try {
            Form stored = forms.getFormContainerById(formId);
            Form update = new Form(formId);
            update.setFormType(stored.getFormType());
            update.setTitle(stored.getTitle());
            for (Field field : fields) {
                update.setFieldValue(field.getFieldName(), field.getFieldValue(), field.getTypeAsEnum());
            }
            forms.updateFormContainer(update);
        } finally {
            forms.unLockFormContainer(reference, false);
        }
        // Verify a fresh server read, rather than trusting the update response to echo supplied values.
        Form reloaded = forms.getFormContainerById(formId);
        for (Field field : fields) {
            String name = field.getFieldName();
            String message = "Fixture field '" + name + "' was not persisted on form " + formId;
            if (field.getTypeAsEnum() == Field.Type.Decimal) {
                TestCase.assertEquals(message, field.getFieldValueAsLong(), reloaded.getFieldValueAsLong(name));
            } else if (field.getTypeAsEnum() == Field.Type.MultipleChoice
                    && UtilGlobal.isBlank(field.getFieldValueAsString())) {
                // Clearing a selection may remove the field value entirely or return an empty selection.
                TestCase.assertTrue(message, UtilGlobal.isBlank(reloaded.getFieldValueAsString(name)));
            } else {
                TestCase.assertEquals(message, field.getFieldValueAsString(), reloaded.getFieldValueAsString(name));
            }
        }
        return reloaded;
    }

    @Test
    public void testGenerateHSMAsymmetricKeyPairRequest() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastHostAlias)) {
            this.testHSMHostConfigRequest();
        }
        TestCase.assertNotNull("Expected 'Key Generation Host'!!!", this.lastHostAlias);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testGenerateHSMAsymmetricKeyPairRequest)");
                return;
            }

            String reqFormType = "Generate HSM Asymmetric Key Pair Request",
                    resultFormType = "HSM Asymmetric Key Pair";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(reqFormType));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(resultFormType));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            FluidItem generateKeyRequest = generateHsmAsymKeyPairRequestItem(
                    "AliasGenAsymKP",
                    UUID.randomUUID().toString(),
                    this.lastHostAlias,
                    "RSA",
                    "Signature Only"
            );

            List<Long> createdIds = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> generateKeyRequest
            );
            TestCase.assertNotNull(createdIds);
            TestCase.assertEquals(itemCount, createdIds.size());

            FluidItem reqById = this.fluidItemByFormId(derClient, createdIds.get(0), true);
            TestCase.assertNotNull(reqById);
            Form reqForm = reqById.getForm();
            TestCase.assertNotNull(reqForm);
            TestCase.assertEquals(FluidItem.FlowState.WorkInProgress, reqById.getFlowState());
            TestCase.assertEquals(reqFormType, reqForm.getFormType());
            TestCase.assertEquals("admin", reqForm.getFieldValueAsString("User Maker"));
            String keyAlias = reqForm.getFieldValueAsString("Alias");
            TestCase.assertNotNull(keyAlias);
            TestCase.assertEquals(this.lastHostAlias, reqForm.getFieldValueAsString("Key Generation Host"));
            TestCase.assertNotNull(reqForm.getFieldValueAsString("Key Purpose"));
            TestCase.assertNotNull(reqForm.getFieldValueAsString("Asymmetric Key Algorithm"));
            TestCase.assertNotNull(reqForm.getFieldValueAsString("Asymmetric Intended Usage"));

            List<Form> descBefore = sqlUtl.getDescendants(reqForm, true, true, true);
            TestCase.assertNotNull(descBefore);
            TestCase.assertEquals("No Key Pair yet!", 0, descBefore.size());

            // Approve to trigger key pair generation:
            createdIds.forEach(id -> this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey));

            FluidItem keyPairItm = awaitGeneratedKey(derClient, uqc, fcc, keyAlias, resultFormType);
            TestCase.assertNotNull(keyPairItm);
            Form keyPairForm = keyPairItm.getForm();
            TestCase.assertNotNull(keyPairForm);
            TestCase.assertEquals(resultFormType, keyPairForm.getFormType());
            TestCase.assertEquals(FluidItem.FlowState.NotInFlow, keyPairItm.getFlowState());
            TestCase.assertEquals("Open", keyPairForm.getState());
            TestCase.assertTrue("Expected key pair to be active.", keyPairForm.getFieldValueAsBoolean("Is Active"));
            TestCase.assertNotNull("Expected Asymmetric Public Key PEM!", keyPairForm.getFieldValueAsString("Asymmetric Public Key"));
            Field privateKeyField = keyPairForm.getField("Asymmetric Private Key");
            TestCase.assertNotNull("Expected HSM-protected asymmetric private key!", privateKeyField);
            TestCase.assertEquals("LMK-protected key blobs require ParagraphText storage",
                    Field.Type.ParagraphText, privateKeyField.getTypeAsEnum());
            String protectedPrivateKey = keyPairForm.getFieldValueAsString("Asymmetric Private Key");
            TestCase.assertFalse("Expected a non-empty LMK-protected key blob", UtilGlobal.isBlank(protectedPrivateKey));
            TestCase.assertFalse("An HSM RSA private key must not be returned as clear PEM",
                    protectedPrivateKey.contains("-----BEGIN"));
            Form persistedKeyPair = fcc.getFormContainerById(keyPairForm.getId());
            TestCase.assertEquals("REST and ASN.1 must return the same complete protected key blob",
                    protectedPrivateKey, persistedKeyPair.getFieldValueAsString("Asymmetric Private Key"));
            TestCase.assertEquals(this.lastKeystoreOrg, keyPairForm.getFieldValueAsString("Organisation"));

            List<Form> descAfter = sqlUtl.getDescendants(reqForm, true, true, true);
            TestCase.assertNotNull(descAfter);
            TestCase.assertEquals("Expected one descendant: the HSM Asymmetric Key Pair!", 1, descAfter.size());

            this.lastAsymKeyPairAlias = keyAlias;
        }
    }

    @Test
    public void testProvisionHSMBackedCertificateRequest() {
        if (this.isConnectionInValid) return;

        if (UtilGlobal.isBlank(this.lastAsymKeyPairAlias)) {
            this.testGenerateHSMAsymmetricKeyPairRequest();
        }
        TestCase.assertNotNull("Expected 'HSM Asymmetric Key Pair' alias!!!", this.lastAsymKeyPairAlias);

        int itemCount = 1, threadCount = 1;
        String flowNameGenHsmKey = "Generate HSM Key";
        try (WebSocketASNDERClient derClient = new WebSocketASNDERClient(
                BASE_URL,
                ADMIN_SERVICE_TICKET_HEX,
                TimeUnit.SECONDS.toMillis(60));
             FlowStepClient flowStepClient = new FlowStepClient(BASE_URL, ADMIN_SERVICE_TICKET);
             GlobalFieldClient gfc = new GlobalFieldClient(BASE_URL, ADMIN_SERVICE_TICKET);
             SQLUtilClient sqlUtl = new SQLUtilClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserClient uc = new UserClient(BASE_URL, ADMIN_SERVICE_TICKET);
             UserQueryClient uqc = new UserQueryClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormContainerClient fcc = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET);
             FormDefinitionClient fdc = new FormDefinitionClient(BASE_URL, ADMIN_SERVICE_TICKET);
        ) {
            if (!isPericardEnabled(gfc)) {
                log.warning("Pericard is not enabled. Skipping test. (testProvisionHSMBackedCertificateRequest)");
                return;
            }

            String reqFormType = "Provision HSM Backed Certificate Request",
                    resultFormType = "HSM Backed Certificate";
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(reqFormType));
            this.formDefsToCleanup.add(fdc.getFormDefinitionByName(resultFormType));

            JobView viewCheckerGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Checker",
                    "Generate HSM Key Checker"
            );
            JobView viewProcResultGenKey = flowStepClient.getStandardJobViewBy(
                    flowNameGenHsmKey,
                    "Generate HSM Key Processed Result",
                    "Generate HSM Key Processed Result"
            );

            PayloadPopulate payPop = derClient.requestFullPayloadPopulate();

            Date validFrom = new Date();
            Date validTo = new Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(365));

            FluidItem certRequest = provisionHSMBackedCertRequestItem(
                    "AliasGenCert",
                    UUID.randomUUID().toString(),
                    this.lastAsymKeyPairAlias,
                    "Test Certificate CN",
                    this.lastKeystoreOrg,
                    "ZA",
                    validFrom,
                    validTo
            );

            List<Long> createdIds = this.submitCycle(
                    payPop, itemCount, threadCount, flowNameGenHsmKey, viewCheckerGenKey,
                    () -> certRequest
            );
            TestCase.assertNotNull(createdIds);
            TestCase.assertEquals(itemCount, createdIds.size());

            FluidItem reqById = this.fluidItemByFormId(derClient, createdIds.get(0), true);
            TestCase.assertNotNull(reqById);
            Form reqForm = reqById.getForm();
            TestCase.assertNotNull(reqForm);
            TestCase.assertEquals(FluidItem.FlowState.WorkInProgress, reqById.getFlowState());
            TestCase.assertEquals(reqFormType, reqForm.getFormType());
            TestCase.assertEquals("admin", reqForm.getFieldValueAsString("User Maker"));
            String certAlias = reqForm.getFieldValueAsString("Alias");
            TestCase.assertNotNull(certAlias);
            TestCase.assertEquals(this.lastAsymKeyPairAlias, reqForm.getFieldValueAsString("Asymmetric Key Pair"));
            TestCase.assertNotNull(reqForm.getFieldValueAsString("Certificate Common Name"));

            List<Form> descBefore = sqlUtl.getDescendants(reqForm, true, true, true);
            TestCase.assertNotNull(descBefore);
            TestCase.assertEquals("No Certificate yet!", 0, descBefore.size());

            // Approve to trigger certificate provisioning:
            createdIds.forEach(id -> this.approveFormId(derClient, uc, fcc, id, viewCheckerGenKey, viewProcResultGenKey));

            sleepForSeconds(3);

            List<FluidItem> certsWithAlias = formsByAliasAndType(uqc, certAlias, resultFormType);
            TestCase.assertNotNull(certsWithAlias);
            TestCase.assertEquals("No HSM Backed Certificate on alias " + certAlias + "!", 1, certsWithAlias.size());

            FluidItem certItm = this.fluidItemByFormId(
                    derClient, certsWithAlias.get(0).getForm().getId(), false
            );
            TestCase.assertNotNull(certItm);
            Form certForm = certItm.getForm();
            TestCase.assertNotNull(certForm);
            TestCase.assertEquals(resultFormType, certForm.getFormType());
            //N need to check the state, likely in processed.
            //TestCase.assertEquals(FluidItem.FlowState.NotInFlow, certItm.getFlowState());
            //TestCase.assertEquals("Open", certForm.getState());
            TestCase.assertNotNull("Expected Certificate PEM!", certForm.getFieldValueAsString("Certificate PEM"));
            TestCase.assertTrue("Expected Certificate PEM to start with '-----BEGIN'!",
                    certForm.getFieldValueAsString("Certificate PEM").startsWith("-----BEGIN"));
            try {
                java.security.cert.X509Certificate certificate = (java.security.cert.X509Certificate)
                        java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(
                                new java.io.ByteArrayInputStream(certForm.getFieldValueAsString("Certificate PEM")
                                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
                certificate.verify(certificate.getPublicKey());
            } catch (java.security.GeneralSecurityException error) {
                throw new AssertionError("HSM-backed self-signed certificate has an invalid signature", error);
            }
            TestCase.assertNotNull("Expected Certificate Serial Number!", certForm.getFieldValueAsString("Certificate Serial Number"));
            TestCase.assertNotNull("Expected Fingerprint SHA One!", certForm.getFieldValueAsString("Fingerprint SHA One"));
            TestCase.assertNotNull("Expected Fingerprint SHA Two Five Six!", certForm.getFieldValueAsString("Fingerprint SHA Two Five Six"));
            TestCase.assertEquals(this.lastKeystoreOrg, certForm.getFieldValueAsString("Organisation"));
            TestCase.assertEquals(this.lastAsymKeyPairAlias, certForm.getFieldValueAsString("Asymmetric Key Pair"));

            List<Form> descAfter = sqlUtl.getDescendants(reqForm, true, true, true);
            TestCase.assertNotNull(descAfter);
            TestCase.assertEquals("Expected one descendant: the HSM Backed Certificate!", 1, descAfter.size());

            this.lastHsmBackedCertAlias = certAlias;
        }
    }

    private static FluidItem generateHsmAsymKeyPairRequestItem(
            String identifierPrefix,
            String identifier,
            String keyGenerationHost,
            String keyAlgorithm,
            String intendedUsage
    ) {
        Form frm = new Form("Generate HSM Asymmetric Key Pair Request", new Date() + " " + identifier);
        frm.setFieldValue("Alias", String.format("%s-%s", identifierPrefix, identifier), Field.Type.Text);
        frm.setFieldValue("Key Purpose", String.format("Key pair for signing. ID: %s", identifier), Field.Type.ParagraphText);
        frm.setFieldValue("Key Generation Host", new MultiChoice(keyGenerationHost), Field.Type.MultipleChoice);
        frm.setFieldValue("Asymmetric Key Algorithm", new MultiChoice(keyAlgorithm), Field.Type.MultipleChoice);
        frm.setFieldValue("Asymmetric Intended Usage", new MultiChoice(intendedUsage), Field.Type.MultipleChoice);
        return new FluidItem(frm);
    }

    private static FluidItem provisionHSMBackedCertRequestItem(
            String identifierPrefix,
            String identifier,
            String asymKeyPairAlias,
            String commonName,
            String orgName,
            String country,
            Date validFrom,
            Date validTo
    ) {
        Form frm = new Form("Provision HSM Backed Certificate Request", new Date() + " " + identifier);
        frm.setFieldValue("Alias", String.format("%s-%s", identifierPrefix, identifier), Field.Type.Text);
        frm.setFieldValue("Asymmetric Key Pair", new MultiChoice(asymKeyPairAlias), Field.Type.MultipleChoice);
        frm.setFieldValue("Certificate Common Name", commonName, Field.Type.Text);
        frm.setFieldValue("Certificate Organization Name", orgName, Field.Type.Text);
        frm.setFieldValue("Certificate Country", country, Field.Type.Text);
        frm.setFieldValue("Certificate Valid From", validFrom, Field.Type.DateTime);
        frm.setFieldValue("Certificate Valid To", validTo, Field.Type.DateTime);
        frm.setFieldValue("Include Issuer Certificate Chain", Boolean.FALSE, Field.Type.TrueFalse);
        return new FluidItem(frm);
    }

    private void modifyAsMakerAndSendOnFormId(
            WebSocketASNDERClient derClient,
            UserClient uc,
            FormContainerClient fcClient,
            Long id,
            JobView viewMaker,
            JobView viewChecker,
            Field ... formFieldUpdates
    ) {
        FluidItem byId = this.fluidItemByFormId(derClient, id, false);
        TestCase.assertNotNull(byId);

        Form form = byId.getForm();
        // Lock and approve.
        this.lockFormContainer(derClient, form, viewMaker, null);

        if (formFieldUpdates != null) {
            for (Field ff: formFieldUpdates) {
                form.setFieldValue(ff.getFieldName(), ff.getFieldValue(), ff.getTypeAsEnum());
            }
        }
        this.updateFormContainer(derClient, form);

        // Approved to be processed!
        this.sendOn(derClient, byId);

        // Check if processed:
        int waitTimeSec = 10;
        List<FluidItem> processedItems = this.executeUntilOrTOFromView(
                derClient, viewChecker, 1, waitTimeSec
        );
        if (processedItems == null) {
            this.printFlowAndFieldHistory(derClient, fcClient, form);
        }
        TestCase.assertNotNull("Checker items is not set after '"+waitTimeSec+"s'!", processedItems);

        // Clear the PI before we clean-up:
        clearPI(derClient, uc.getLoggedInUserInformation());
    }

    private void printFlowAndFieldHistory(
            WebSocketASNDERClient derClient,
            FormContainerClient fcClient,
            Form form
    ) {
        List<FormHistoricData> getHistory = this.getHistory(derClient, form, true);
        List<FormFlowHistoricData> flowHistoryData = fcClient.getFormFlowHistoricData(form);

        System.out.println("-----> Field History Data:");
        getHistory.forEach(h -> {
            System.out.println(h.toString());
        });
        System.out.println("-----> Flow History Data:");
        flowHistoryData.forEach(h -> {
            System.out.println(h.toString());
        });
    }

    private void approveFormId(
            WebSocketASNDERClient derClient,
            UserClient uc,
            FormContainerClient fcClient,
            Long id,
            JobView viewChecker,
            JobView viewProcResult
    ) {
        FluidItem byId = this.fluidItemByFormId(derClient, id, false);
        TestCase.assertNotNull(byId);

        // Approval updates use REST so dynamic choices are not round-tripped through
        // the ASN.1 dictionary. Lock/update responses are not authoritative snapshots.
        Form form = approveRequest(fcClient, id, viewChecker);
        byId.setForm(new Form(id));

        // Approved to be processed!
        this.sendOn(derClient, byId);

        // Check if processed:
        int waitTimeSec = 30;
        List<FluidItem> processedItems = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            List<FluidItem> candidates = this.executeUntilOrTOFromView(derClient, viewProcResult, 1, 1);
            if (candidates != null && candidates.stream().anyMatch(item ->
                    item.getForm() != null && id.equals(item.getForm().getId()))) {
                processedItems = candidates;
                break;
            }
        }
        if (processedItems == null) {
            List<FormHistoricData> getHistory = this.getHistory(derClient, form, true);
            List<FormFlowHistoricData> flowHistoryData = fcClient.getFormFlowHistoricData(form);

            System.out.println("-----> Field History Data:");
            getHistory.forEach(h -> {
                System.out.println(h.toString());
            });
            System.out.println("-----> Flow History Data:");
            flowHistoryData.forEach(h -> {
                System.out.println(h.toString());
            });
        }
        TestCase.assertNotNull("Processed items is not set after '"+waitTimeSec+"s'!", processedItems);

        derClient.requestFullPayloadPopulate();
        FluidItem result = this.fluidItemByFormId(derClient, id, true);
        String processingResult = result.getRouteFieldValueAsString("Processed Description");
        TestCase.assertFalse("Pericard request " + id + " failed: " + processingResult,
                processingResult != null && processingResult.startsWith("Error:"));

        // Clear the PI before we clean-up:
        clearPI(derClient, uc.getLoggedInUserInformation());
    }

    static Form approveRequest(FormContainerClient forms, Long id, JobView checker) {
        forms.lockFormContainer(new Form(id), checker);
        Form form = forms.getFormContainerById(id);
        TestCase.assertNotNull("Approval request not found: " + id, form);
        String organisation = form.getFieldValueAsString("Organisation");
        form.setFieldValue("User Checker Decision", new MultiChoice("Approve"), Field.Type.MultipleChoice);
        forms.updateFormContainer(form);

        // Verify persistence before advancing the workflow. Do not use an update echo
        // as the source for another write or silently repair a lost business field.
        Form saved = forms.getFormContainerById(id);
        TestCase.assertNotNull("Approved request not found: " + id, saved);
        TestCase.assertEquals("Approval was not persisted for request " + id,
                "Approve", saved.getFieldValueAsString("User Checker Decision"));
        TestCase.assertEquals("Approval changed Organisation on request " + id,
                organisation, saved.getFieldValueAsString("Organisation"));
        return saved;
    }

    public static final String[] COUNTRIES = {"ZA", "NL", "AD", "FR"};

    private static FluidItem orgOnboardItem(String identifier) {
        Form frm = new Form("Organisation Onboard Request", new Date().toString()+ " "+identifier);
        frm.setFieldValue("Contact Number", String.format("CellNr-%s", identifier), Field.Type.Text);
        frm.setFieldValue("Entity Name", String.format("OrgName-%s", identifier), Field.Type.Text);
        frm.setFieldValue("Registration Number", String.format("Reg-%s", identifier), Field.Type.Text);
        
        frm.setFieldValue("Country", new MultiChoice(
                COUNTRIES[(int) (Math.random() * COUNTRIES.length)]
        ), Field.Type.MultipleChoice);
        return new FluidItem(frm);
    }

    private static FluidItem ksLoadItem(
            String org,
            String keystoreType,
            String keystoreProvider,
            String keystorePass,
            String keystoreKeyPass,
            String identifier,
            byte[] keystoreBytes
    ) {
        Form frm = new Form("Keystore Request", new Date().toString()+ " "+identifier);
        frm.setFieldValue("Alias", String.format("AliasKS-%s", identifier), Field.Type.Text);
        frm.setFieldValue("Keystore Password", keystorePass, Field.Type.TextEncrypted);
        frm.setFieldValue("Keystore Private Key Password", keystoreKeyPass, Field.Type.TextEncrypted);

        frm.setFieldValue("Organisation", new MultiChoice(org), Field.Type.MultipleChoice);
        frm.setFieldValue("Keystore Type", new MultiChoice(keystoreType), Field.Type.MultipleChoice);
        frm.setFieldValue("Keystore Provider", new MultiChoice(keystoreProvider), Field.Type.MultipleChoice);

        FluidItem fldItm = new FluidItem(frm);
        fldItm.setAttachments(new ArrayList<>());
        fldItm.getAttachments().add(new Attachment(keystoreBytes, "thestore.jks", "application/pkcs12"));
        return fldItm;
    }

    public static final String[] HSM_COMMAND_TYPES = {"Thales Host Command Set", "Atalla Command Language","Futurex Cryptographic Command Language"};

    private Form createHostWithEntriesAndExec(
            WebSocketASNDERClient derClient,
            PayloadPopulate payPop,
            String hostAlias,
            String existingOrg,
            String existingKSAlias
    ) {
        Form frmHost = new Form("HSM Host", new Date().toString());

        frmHost.setFieldValue("Alias", hostAlias, Field.Type.Text);
        frmHost.setFieldValue("Organisation", new MultiChoice(existingOrg), Field.Type.MultipleChoice);
        frmHost.setFieldValue("HSM Command Type", new MultiChoice(
                System.getProperty("fluid.test.pericard.hsm.commandType",
                        HSM_COMMAND_TYPES[(int) (Math.random() * HSM_COMMAND_TYPES.length)])
        ), Field.Type.MultipleChoice);

        String lmkMode = System.getProperty("fluid.test.pericard.hsm.lmkMode");
        if (lmkMode != null) {
            frmHost.setFieldValue("LMK Mode", new MultiChoice(lmkMode), Field.Type.MultipleChoice);
            frmHost.setFieldValue("Message Header Length", 4, Field.Type.Decimal);
        }

        Form createdHostForm = this.createFormContainer(
                derClient,
                payPop,
                frmHost
        );
        Form parentForm = new Form(createdHostForm.getId());

        // TB - Keystore
        Form tbFormHostCommsKs = new Form("Host Communication Keystore", "Host Comms "+new Date().toString());
        tbFormHostCommsKs.setFieldValue("Keystore Alias", new MultiChoice(existingKSAlias), Field.Type.MultipleChoice);
        tbFormHostCommsKs.setFieldValue("Use Until", new Date(
                System.currentTimeMillis() + TimeUnit.DAYS.toMillis(31)
        ), Field.Type.DateTime);

        // Persist fixtures through REST and read them back. Dynamic keystore choices
        // must not be lost through an out-of-date ASN.1 choice dictionary.
        try (FormContainerClient forms = new FormContainerClient(BASE_URL, ADMIN_SERVICE_TICKET)) {
            // A communication keystore opts the runner into TLS, even without Use TLS.
            // External TLS fixtures always retain this association; plain TCP is a legacy opt-in.
            boolean loopbackSimulator = Boolean.getBoolean("fluid.test.pericard.hsm.loopbackSimulator");
            TestCase.assertFalse("External HSM TLS must retain its communication keystore",
                    this.externalHsmTls != null && loopbackSimulator);
            String host = System.getProperty("fluid.test.pericard.hsm.host", "127.0.0.1");
            if (loopbackSimulator) {
                TestCase.assertEquals("The plain TCP simulator must remain on loopback", "127.0.0.1", host);
            } else {
                TableRecord keystore = forms.createTableRecord(new TableRecord(
                        tbFormHostCommsKs, parentForm, new Field("Host Communication Keystore Entries")));
                Form storedKeystore = forms.getFormContainerById(keystore.getFormContainer().getId());
                TestCase.assertEquals("HSM host keystore alias was not persisted", existingKSAlias,
                        storedKeystore.getFieldValueAsString("Keystore Alias"));
                createdHostForm.setFieldValue("Host Communication Keystore Entries",
                        new TableField(java.util.Collections.singletonList(storedKeystore)), Field.Type.Table);
            }

            Form endpoint = new Form("HSM Host Endpoint", "Host Endpoint " + new Date());
            int port = Integer.getInteger("fluid.test.pericard.hsm.port", 21121);
            endpoint.setFieldValue("HSM Host", host, Field.Type.Text);
            endpoint.setFieldValue("HSM Port", port, Field.Type.Decimal);
            TableRecord savedEndpoint = forms.createTableRecord(new TableRecord(
                    endpoint, parentForm, new Field("Host Endpoint Entries")));
            Form storedEndpoint = forms.getFormContainerById(savedEndpoint.getFormContainer().getId());
            TestCase.assertEquals(host, storedEndpoint.getFieldValueAsString("HSM Host"));
            TestCase.assertEquals(port, storedEndpoint.getFieldValueAsInt("HSM Port").intValue());
            createdHostForm.setFieldValue("Host Endpoint Entries",
                    new TableField(java.util.Collections.singletonList(storedEndpoint)), Field.Type.Table);
        }
        payPop = derClient.requestFullPayloadPopulate();

        // 3. Save to create the alias.
        CustomWebAction cwAct = this.execCustomAction(
                derClient, payPop, new CustomWebAction(createdHostForm, "Save")
        );
        Form execResultForm = cwAct.getForm();
        TestCase.assertNotNull(execResultForm);

        this.unLockFormContainer(derClient, createdHostForm, false, true, null);

        return createdHostForm;
    }

    private static FluidItem generateHsmKeyRequestItem(
            String identifierPrefix,
            String identifier,
            String keyGenerationHost,
            String keyUsage
    ) {
        Form frm = new Form("Generate HSM Key Request", new Date().toString()+ " "+identifier);
        frm.setFieldValue("Alias", String.format("%s-%s", identifierPrefix, identifier), Field.Type.Text);
        frm.setFieldValue("Key Purpose", String.format("This is purpose. ID: %s", identifier), Field.Type.ParagraphText);
        frm.setFieldValue("Key Generation Host", new MultiChoice(keyGenerationHost), Field.Type.MultipleChoice);
        frm.setFieldValue("HSM Key Type or Usage", new MultiChoice(keyUsage), Field.Type.MultipleChoice);
        frm.setFieldValue("HSM Key Scheme", new MultiChoice("Thales Key Block"), Field.Type.MultipleChoice);
        frm.setFieldValue("HSM Key Algorithm", new MultiChoice("Triple Length DES Key"), Field.Type.MultipleChoice);
        frm.setFieldValue("HSM Key Mode of Use", new MultiChoice("None (No Restrictions)"), Field.Type.MultipleChoice);
        frm.setFieldValue("HSM Key Version Number", 1, Field.Type.Decimal);
        frm.setFieldValue("HSM Key Exportability", new MultiChoice("Exported in a Trusted Key Block"), Field.Type.MultipleChoice);

        return new FluidItem(frm);
    }

    protected List<FluidItem> executeUntilOrTOFromView(
            WebSocketASNDERClient derClient,
            JobView view,
            int attemptCount,
            int maxWaitSeconds
    ) {
        BaseTransmission btListAtt = new BaseTransmission(ASNGlobal.Type.JOB_VIEW);// <= Req Type
        btListAtt.setRequestObject(new RequestObject(ASNGlobal.Path.FlowItem.ITEMS_FOR_VIEW));
        btListAtt.setTransmissionObject(view);
        
        for (int iter = 0; iter < maxWaitSeconds; iter++) {
            this.sleepForSeconds(3);
            try {
                BaseTransmission btItems = derClient.request(btListAtt);
                FluidItemListing flItmListing = (FluidItemListing) btItems.getTransmissionObject();
                List<FluidItem> attempt = flItmListing.getListing();
                if (attempt != null && attempt.size() >= attemptCount) return attempt;
                else if (attempt != null) {
                    log.info("DER: Not yet at "+attemptCount+", at "+attempt.size()+" items.");
                }
            } catch (FluidClientException fce) {
                if (fce.getErrorCode() != FluidClientException.ErrorCode.NO_RESULT) throw fce;
                if (attemptCount == 0) return null;
            }
        }
        return null;
    }

    /** The parent request can finish before its generated child's introduction rules run. */
    private FluidItem awaitGeneratedKey(
            WebSocketASNDERClient derClient,
            UserQueryClient queries,
            FormContainerClient forms,
            String alias,
            String formType
    ) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        FluidItem latest = null;
        String state = "not created";
        do {
            List<FluidItem> matches = null;
            try {
                matches = formsByAliasAndType(queries, alias, formType);
            } catch (FluidClientException error) {
                // A child may not exist yet; authentication/server errors must still fail immediately.
                if (error.getErrorCode() != NO_RESULT) throw error;
            }
            if (matches != null && !matches.isEmpty()) {
                TestCase.assertEquals("Multiple " + formType + " records for alias " + alias, 1, matches.size());
                // Refresh on every attempt; the query result alone is not a completion signal.
                derClient.requestFullPayloadPopulate();
                latest = this.fluidItemByFormId(derClient, matches.get(0).getForm().getId(), false);
                Form form = latest.getForm();
                Boolean active = form.getFieldValueAsBoolean("Is Active");
                state = "formId=" + form.getId() + ", itemFlowState=" + latest.getFlowState()
                        + ", formFlowState=" + form.getFlowState() + ", state=" + form.getState()
                        + ", active=" + active;
                if (latest.getFlowState() == FluidItem.FlowState.NotInFlow
                        && FluidItem.FlowState.NotInFlow.name().equals(form.getFlowState())
                        && "Open".equals(form.getState())
                        && ("Software Data Encryption Key".equals(formType) || Boolean.TRUE.equals(active))) {
                    return latest;
                }
            }
            if (System.nanoTime() >= deadline) break;
            sleepForSeconds(1);
        } while (System.nanoTime() < deadline);

        AssertionError failure = new AssertionError("Timed out after 60s waiting for " + formType
                + " with alias " + alias + " to activate and exit its workflow. Last state: " + state);
        if (latest != null) {
            try {
                List<FormFlowHistoricData> history = forms.getFormFlowHistoricData(latest.getForm());
                System.out.println("Generated key workflow history for form " + latest.getForm().getId() + ":");
                if (history != null) history.forEach(entry -> System.out.println(entry.toString()));
            } catch (RuntimeException diagnosticError) {
                failure.addSuppressed(diagnosticError);
            }
        }
        throw failure;
    }

    private List<FluidItem> formsByAliasAndType(
            UserQueryClient uqClient,
            String alias,
            String formType
    ) {
        UserQuery uq = new UserQuery();
        uq.setName("Form Type by Alias");
        uq.setInputs(UtilGlobal.toListSafe(
                new Field("Alias", alias),
                new Field("Form Type", new MultiChoice(formType))
        ));
        return uqClient.executeUserQuery(
                uq,
                true,//Ancestor
                true,//Calc Labels
                100,
                0,
                false// Force DB
        );
    }

    @Override
    @After
    public void destroy() {
        PerfStats.printOutcomes();

        log.info("Pericard: Destroying test and cleaning up...");
        super.destroy();
    }

    public static final String IS_ENABLED_PERICARD = "Is Enabled Pericard";
    private boolean isPericardEnabled(GlobalFieldClient gfc) {
        String sysPropVal = UtilGlobal.getProperty(
                System.getProperties(),
                IS_ENABLED_PERICARD,
                UtilGlobal.EMPTY
        );
        if (UtilGlobal.isNotBlank(sysPropVal)) {
            log.info("SystemProperty: Field enabled exists and of type Text: "+IS_ENABLED_PERICARD);
            return isModeEnabled(sysPropVal.trim().toLowerCase());
        }

        try {
            Field enabled = gfc.getFieldValueByName(IS_ENABLED_PERICARD);
            if (enabled == null) {
                return false;
            }
            Boolean boolVal = enabled.getFieldValueAsBoolean();
            if (boolVal != null && boolVal) return true;

            String asTxt = enabled.getFieldValueAsString();
            if (UtilGlobal.isNotBlank(asTxt)) {
                return isModeEnabled(asTxt.trim().toLowerCase());
            }
            else return false;
        } catch (FluidClientException fce) {
            if (fce.getErrorCode() != NO_RESULT) {
                throw fce;
            }
            return false;
        }
    }

    private static boolean isModeEnabled(String fieldValue) {
        return (UtilGlobal.isAnyTrue(
                "true".equals(fieldValue),
                "1".equals(fieldValue),
                "yes".equals(fieldValue)
        ));
    }

}
