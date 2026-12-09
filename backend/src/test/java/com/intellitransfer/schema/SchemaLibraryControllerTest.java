package com.intellitransfer.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellitransfer.security.Access;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

class SchemaLibraryControllerTest {
    private final SchemaModel model = mock(SchemaModel.class);
    private final SchemaLibraryController controller = new SchemaLibraryController(mock(SchemaCatalog.class), model,
            new ObjectMapper(), new Access(mock(JdbcClient.class)));

    @Test
    void proposalKeepsFieldMetadataAndRequiresAWellFormedModelResponse() {
        when(model.available()).thenReturn(true);
        when(model.complete(anyString(),anyString())).thenReturn("""
                {"description":"Account snapshot","layouts":[{"name":"Header","fields":[
                    {"name":"customer_id","type":"STRING","description":"Anonymous customer reference",
                    "required":"UNKNOWN","pii":"REVIEW","pci":"NO","start":null,"end":null}
                ]}]}
                """);
        var proposal = controller.suggest(actor("OWNER"),material());
        assertThat(proposal.format()).isEqualTo("Vendor Format");
        assertThat(proposal.layouts().getFirst().fields().getFirst().required()).isEqualTo(SchemaDefinition.Requirement.UNKNOWN);
        assertThat(proposal.layouts().getFirst().fields().getFirst().pci()).isEqualTo(SchemaDefinition.Sensitivity.NO);

        when(model.complete(anyString(),anyString())).thenReturn("""
                {"layouts":[{"name":"Broken","fields":[{"name":"amount","type":"DECIMAL"}]}]}
                """);
        assertThatThrownBy(() -> controller.suggest(actor("OWNER"),material()))
                .isInstanceOfSatisfying(ResponseStatusException.class,error -> assertThat(error.getStatusCode().value()).isEqualTo(502));
    }

    @Test
    void generationRequiresAnEditingRoleAndConfiguredProvider() {
        assertThatThrownBy(() -> controller.suggest(actor("VIEWER"),material()))
                .isInstanceOfSatisfying(ResponseStatusException.class,error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> controller.suggest(actor("OWNER"),material()))
                .isInstanceOfSatisfying(ResponseStatusException.class,error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    private static UsernamePasswordAuthenticationToken actor(String role) {
        return new UsernamePasswordAuthenticationToken("actor","",List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static SchemaLibraryController.Material material() {
        return new SchemaLibraryController.Material("Customer spec","Vendor Format","Partner spec","Fields: customer_id.");
    }
}
