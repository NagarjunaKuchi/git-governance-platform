package com.example.governance.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class GitHubChecksTest {
    /** GitHub's download is a PKCS#1 key; openssl makes one the same way. */
    @Test
    void readsAPkcs1KeyAndSignsAVerifiableToken(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("app.pem");
        var openssl = new ProcessBuilder("openssl", "genrsa", "-traditional", "-out", file.toString(), "2048")
                .redirectErrorStream(true).start();
        openssl.getInputStream().readAllBytes();
        assertThat(openssl.waitFor()).isZero();
        String pem = Files.readString(file);
        assertThat(pem).startsWith("-----BEGIN RSA PRIVATE KEY-----");
        String oneLine = Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));

        for (String form : new String[] {pem, oneLine}) {
            var checks = new GitHubChecks(JsonMapper.builder().build(), "https://api.github.com", "42", form,
                    Clock.systemUTC());
            String[] jwt = checks.jwt().split("\\.");
            var key = (RSAPrivateCrtKey) GitHubChecks.parseKey(form);
            var verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent())));
            verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
            assertThat(verifier.verify(Base64.getUrlDecoder().decode(jwt[2]))).isTrue();
            assertThat(new String(Base64.getUrlDecoder().decode(jwt[1]), StandardCharsets.UTF_8)).contains("\"iss\":\"42\"");
        }
    }

    @Test
    void refusesHalfAConfigurationAndAnUnreadableKey() {
        var json = JsonMapper.builder().build();
        assertThat(new GitHubChecks(json, "https://api.github.com", "", "", Clock.systemUTC()).enabled()).isFalse();
        assertThatThrownBy(() -> new GitHubChecks(json, "https://api.github.com", "42", "", Clock.systemUTC()))
                .hasMessageContaining("Set both");
        assertThatThrownBy(() -> new GitHubChecks(json, "https://api.github.com", "42", "nonsense", Clock.systemUTC()))
                .hasMessageContaining("not a readable RSA private key");
    }
}
