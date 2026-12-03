package com.fluidbpm.ws.client.v1.pericard;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Map;
import java.util.Properties;

/** Image-exported client identity and server trust for the external HSM workflow tests. */
final class PericardTlsFixture {
    static final String ENABLED = "fluid.test.pericard.hsm.externalTls";
    static final String KEYSTORE = "fluid.test.pericard.hsm.keystore";
    static final String LOOPBACK_SIMULATOR = "fluid.test.pericard.hsm.loopbackSimulator";
    static final String PASSWORD_ENV = "FAKE_HSM_TLS_PASSWORD";

    private final byte[] bytes;
    private final String password;
    private final int entryCount;

    private PericardTlsFixture(byte[] bytes, String password, int entryCount) {
        this.bytes = bytes;
        this.password = password;
        this.entryCount = entryCount;
    }

    static PericardTlsFixture configured() {
        return load(System.getProperties(), System.getenv());
    }

    static PericardTlsFixture load(Properties properties, Map<String, String> environment) {
        String enabled = properties.getProperty(ENABLED, "false");
        if (!"true".equals(enabled) && !"false".equals(enabled)) {
            throw new IllegalArgumentException(ENABLED + " must be true or false");
        }
        if (!Boolean.parseBoolean(enabled)) return null;
        if (Boolean.parseBoolean(properties.getProperty(LOOPBACK_SIMULATOR))) {
            throw new IllegalArgumentException("External HSM TLS cannot use " + LOOPBACK_SIMULATOR);
        }
        String location = properties.getProperty(KEYSTORE);
        if (location == null || location.trim().isEmpty()) {
            throw new IllegalArgumentException("Set " + KEYSTORE + " to the HSM image's exported client.p12");
        }
        String password = environment.get(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Set " + PASSWORD_ENV + " to the HSM image's build password");
        }
        Path path = Paths.get(location);
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("External HSM TLS client keystore is missing or unreadable: " + path);
        }
        char[] chars = password.toCharArray();
        try {
            byte[] bytes = Files.readAllBytes(path);
            // PKCS12 is an ASN.1 sequence; reject JKS even on JDKs with dual-format loading.
            if (bytes.length == 0 || bytes[0] != 0x30) {
                throw new IllegalArgumentException("External HSM TLS client keystore must be PKCS12");
            }
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (ByteArrayInputStream input = new ByteArrayInputStream(bytes)) {
                store.load(input, chars);
            }
            boolean identity = false, trust = false;
            Enumeration<String> aliases = store.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (store.isKeyEntry(alias)) {
                    Certificate[] chain = store.getCertificateChain(alias);
                    if (store.getKey(alias, chars) instanceof PrivateKey && chain != null && chain.length > 0) {
                        identity = true;
                    }
                }
                if (store.isCertificateEntry(alias)) trust = true;
            }
            if (!identity || !trust) {
                throw new IllegalArgumentException(
                        "External HSM TLS keystore requires a private-key identity and trusted server certificate");
            }
            return new PericardTlsFixture(bytes, password, store.size());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "Cannot load external HSM TLS keystore; verify the PKCS12 file and " + PASSWORD_ENV, e);
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    byte[] bytes() {
        return bytes.clone();
    }

    String password() {
        return password;
    }

    int entryCount() {
        return entryCount;
    }
}
