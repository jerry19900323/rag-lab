package com.example.raglab.infrastructure.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.raglab.application.ModelConfigurationUnavailableException;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ModelSecretCipherTest {

    @Test
    void encryptsWithDifferentNoncesAndDecrypts() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        ModelSecretCipher cipher = new ModelSecretCipher(key);

        String first = cipher.encrypt("private-api-key");
        String second = cipher.encrypt("private-api-key");

        assertThat(first).isNotEqualTo(second).doesNotContain("private-api-key");
        assertThat(cipher.decrypt(first)).isEqualTo("private-api-key");
    }

    @Test
    void rejectsMissingEncryptionKey() {
        ModelSecretCipher cipher = new ModelSecretCipher("");
        assertThatThrownBy(() -> cipher.encrypt("secret"))
                .isInstanceOf(ModelConfigurationUnavailableException.class);
    }
}
