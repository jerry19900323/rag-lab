package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class Sha256HashServiceTest {

    private final Sha256HashService service = new Sha256HashService();

    @Test
    void shouldProduceStableLowercaseSha256() {
        assertThat(service.hashText("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void shouldHashStreamToTheSameValueAsTheOriginalByteArray() throws IOException {
        byte[] input = "内容跨多个编码字符 — streaming hash".getBytes(StandardCharsets.UTF_8);

        assertThat(service.hashStream(new ByteArrayInputStream(input)))
                .isEqualTo(service.hashBytes(input));
    }
}
