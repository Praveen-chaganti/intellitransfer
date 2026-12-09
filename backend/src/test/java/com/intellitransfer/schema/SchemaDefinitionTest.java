package com.intellitransfer.schema;

import static com.intellitransfer.schema.SchemaDefinition.DataType.DECIMAL;
import static com.intellitransfer.schema.SchemaDefinition.DataType.STRING;
import static com.intellitransfer.schema.SchemaDefinition.Requirement.REQUIRED;
import static com.intellitransfer.schema.SchemaDefinition.Sensitivity.NO;
import static com.intellitransfer.schema.SchemaDefinition.Sensitivity.REVIEW;
import static com.intellitransfer.schema.SchemaDefinition.Sensitivity.YES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class SchemaDefinitionTest {
    @Test
    void achTemplateCoversEach94CharacterLayoutAndDistinguishesPiiFromPci() {
        var template = AchSchemaTemplate.create();
        template.check();
        assertThat(template.layouts()).hasSize(7);
        for (var layout : template.layouts()) {
            int next = 1;
            for (var field : layout.fields()) {
                assertThat(field.start()).isEqualTo(next);
                next = field.end() + 1;
            }
            assertThat(layout.recordLength()).isEqualTo(94);
            assertThat(next).isEqualTo(95);
        }

        var entries = template.layouts().stream().filter(layout -> layout.name().equals("Entry detail")).findFirst().orElseThrow();
        assertThat(entries.fields()).anySatisfy(field -> {
            assertThat(field.name()).isEqualTo("dfi_account_number");
            assertThat(field.pii()).isEqualTo(YES);
            assertThat(field.pci()).isEqualTo(NO);
            assertThat(field.type()).isEqualTo(STRING);
        }).anySatisfy(field -> {
            assertThat(field.name()).isEqualTo("amount");
            assertThat(field.type()).isEqualTo(DECIMAL);
            assertThat(field.start()).isEqualTo(30);
            assertThat(field.end()).isEqualTo(39);
        });
    }

    @Test
    void acceptsCustomHierarchicalFieldsAndRejectsOverlappingOrIncompletePositions() {
        var custom = new SchemaDefinition("Customer feed","Vendor format 3",null,null,List.of(
                new SchemaDefinition.Layout("Customer","Root record",null,null,List.of(
                        field("customer.accountId",null,null),field("customer.email",null,null)))));
        assertThatCode(custom::check).doesNotThrowAnyException();

        assertThatThrownBy(() -> positioned(field("id",1,5),field("name",5,10)).check())
                .hasMessageContaining("must not overlap");
        assertThatThrownBy(() -> positioned(field("id",1,5),field("name",6,15)).check())
                .hasMessageContaining("within the record");
        assertThatThrownBy(() -> positioned(field("id",1,null)).check()).hasMessageContaining("1-based range");
        assertThatThrownBy(() -> positioned(field("id",1,4),field(" id ",5,8)).check())
                .hasMessageContaining("unique within a layout");
    }

    private static SchemaDefinition positioned(SchemaDefinition.Field... fields) {
        return new SchemaDefinition("Fixed records","Fixed-width",null,null,List.of(
                new SchemaDefinition.Layout("Record",null,null,10,List.of(fields))));
    }

    private static SchemaDefinition.Field field(String name, Integer start, Integer end) {
        return new SchemaDefinition.Field(name,STRING,"Identifier",REQUIRED,YES,REVIEW,null,start,end);
    }
}
