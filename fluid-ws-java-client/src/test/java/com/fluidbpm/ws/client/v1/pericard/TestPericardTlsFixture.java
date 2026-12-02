package com.fluidbpm.ws.client.v1.pericard;

import com.fluidbpm.ws.client.v1.crypto.KeystoreTestUtil;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Collections;
import java.util.Properties;

import static org.junit.Assert.*;

/** Offline checks; no Fluid, Docker or HSM connection is needed. */
public class TestPericardTlsFixture {
    private static final String PASSWORD = "fixture-password";
    private static byte[] exportedClient;

    @Rule
    public TemporaryFolder files = new TemporaryFolder();

    @BeforeClass
    public static void makeClientStore() throws Exception {
        byte[] generated = KeystoreTestUtil.testKeystore("PKCS12", PASSWORD.toCharArray(), PASSWORD.toCharArray());
        KeyStore store = open(generated);
        store.deleteEntry("testkey2");
        exportedClient = encode(store);
    }

    @Test
    public void importsTheExportedIdentityAndTrustWithActualEntryCount() throws Exception {
        PericardTlsFixture fixture = load(settings(), PASSWORD);
        assertArrayEquals(exportedClient, fixture.bytes());
        assertEquals(PASSWORD, fixture.password());
        assertEquals(2, fixture.entryCount());
        KeyStore store = open(fixture.bytes());
        assertNotNull(store.getKey("testkey", PASSWORD.toCharArray()));
        assertTrue(store.isCertificateEntry("trustedca"));
    }

    @Test
    public void disabledModeKeepsTheGeneratedLocalFixture() {
        assertNull(PericardTlsFixture.load(new Properties(), Collections.emptyMap()));
    }

    @Test
    public void rejectsInvalidModeAndPlaintextCombination() throws Exception {
        Properties properties = settings();
        properties.setProperty(PericardTlsFixture.ENABLED, "tru");
        expectFailure(properties, PASSWORD, "must be true or false");
        properties.setProperty(PericardTlsFixture.ENABLED, "true");
        properties.setProperty(PericardTlsFixture.LOOPBACK_SIMULATOR, "true");
        expectFailure(properties, PASSWORD, "cannot use");
    }

    @Test
    public void requiresTheExportedFileAndPassword() throws Exception {
        Properties properties = settings();
        properties.remove(PericardTlsFixture.KEYSTORE);
        expectFailure(properties, PASSWORD, PericardTlsFixture.KEYSTORE);
        properties.setProperty(PericardTlsFixture.KEYSTORE, files.getRoot().toPath().resolve("missing.p12").toString());
        expectFailure(properties, PASSWORD, "missing or unreadable");
        properties = settings();
        expectFailure(properties, null, PericardTlsFixture.PASSWORD_ENV);
        expectFailure(properties, "", PericardTlsFixture.PASSWORD_ENV);
    }

    @Test
    public void rejectsIncorrectPasswordAndMalformedKeystore() throws Exception {
        Properties properties = settings();
        expectFailure(properties, "incorrect-password", "Cannot load");
        Path file = pathFrom(properties);
        Files.write(file, new byte[] {0x30, 0x01, 0x02});
        expectFailure(properties, PASSWORD, "Cannot load");
        Files.write(file, new byte[] {0x01, 0x02, 0x03});
        expectFailure(properties, PASSWORD, "must be PKCS12");
    }

    @Test
    public void requiresBothPrivateKeyAndTrustCertificate() throws Exception {
        Properties properties = settings();
        KeyStore store = open(exportedClient);
        store.deleteEntry("trustedca");
        Files.write(pathFrom(properties), encode(store));
        expectFailure(properties, PASSWORD, "private-key identity and trusted server certificate");
        store = open(exportedClient);
        store.deleteEntry("testkey");
        Files.write(pathFrom(properties), encode(store));
        expectFailure(properties, PASSWORD, "private-key identity and trusted server certificate");
    }

    private Properties settings() throws Exception {
        Path path = files.newFile().toPath();
        Files.write(path, exportedClient);
        Properties properties = new Properties();
        properties.setProperty(PericardTlsFixture.ENABLED, "true");
        properties.setProperty(PericardTlsFixture.KEYSTORE, path.toString());
        return properties;
    }

    private static Path pathFrom(Properties properties) {
        return java.nio.file.Paths.get(properties.getProperty(PericardTlsFixture.KEYSTORE));
    }

    private static PericardTlsFixture load(Properties properties, String password) {
        return PericardTlsFixture.load(properties, password == null ? Collections.emptyMap()
                : Collections.singletonMap(PericardTlsFixture.PASSWORD_ENV, password));
    }

    private static void expectFailure(Properties properties, String password, String message) {
        try {
            load(properties, password);
            fail("Expected invalid external TLS configuration");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }

    private static KeyStore open(byte[] bytes) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (ByteArrayInputStream input = new ByteArrayInputStream(bytes)) {
            store.load(input, PASSWORD.toCharArray());
        }
        return store;
    }

    private static byte[] encode(KeyStore store) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        store.store(output, PASSWORD.toCharArray());
        return output.toByteArray();
    }
}
