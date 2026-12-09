package com.intellitransfer.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class SchemaEngineTest {
    private final SchemaEngine schemas = new SchemaEngine(new ObjectMapper());

    @Test
    void discoversFormatsAndGeneratesDistinctValidChallenges() throws Exception {
        for (var schema : List.of(
                schemas.infer("id;\"amount, USD\"\n001;12.50\n",null,null),
                schemas.infer("[{\"id\":\"123\",\"number\":5}]",null,null),
                schemas.infer("<rows><item><amount>123</amount></item></rows>",null,null),
                schemas.infer("ABC12\n", FileSchema.Format.FIXED,List.of(3,2)))) {
            byte[] first = schemas.synthetic(schema);
            byte[] second = schemas.synthetic(schema);
            assertThat(first).isNotEqualTo(second);
            schemas.validate(new ByteArrayInputStream(first),schema,false);
            schemas.validate(new ByteArrayInputStream(second),schema,false);
        }
    }

    @Test
    void rejectsSchemaDriftAndSensitiveFields() throws Exception {
        var schema = schemas.infer("reference,amount,email\nA1,9.95,test@example.invalid\n",null,null);
        assertThat(schema.fields().getLast().classification()).isEqualTo(FileSchema.Classification.SENSITIVE);
        assertThatThrownBy(() -> schemas.validate(input("amount,reference,email\n9.95,A1,x\n"),schema,false))
                .hasMessageContaining("structure differs");
        assertThatThrownBy(() -> schemas.validate(input("reference,amount,email\nA1,wrong,x\n"),schema,false))
                .hasMessageContaining("approved type");
        assertThatThrownBy(() -> schemas.validate(input("reference,amount,email\nA1,9.95,x\n"),schema,true))
                .hasMessageContaining("blocked");
    }

    @Test
    void rejectsDuplicateJsonPropertiesAndXmlDocumentTypes() {
        assertThatThrownBy(() -> schemas.infer("{\"name\":\"a\",\"name\":\"b\"}",null,null)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> schemas.infer("<!DOCTYPE row><row><a>2</a></row>",null,null))
                .hasMessageContaining("prohibited");
    }

    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
