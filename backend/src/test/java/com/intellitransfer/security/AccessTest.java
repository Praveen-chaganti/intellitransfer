package com.intellitransfer.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

class AccessTest {
    private final Access access = new Access(mock(JdbcClient.class));
    private final Access.Scope partner = new Access.Scope(UUID.randomUUID(),"External","file-owner","partner-intake");

    @Test
    void ownerBindingAndIntakeBindingAreIndependent() {
        assertThat(access.owns(actor("file-owner","OWNER"),partner)).isTrue();
        assertThat(access.owns(actor("another-owner","OWNER"),partner)).isFalse();
        assertThat(access.canPush(actor("partner-intake","PARTNER"),partner)).isTrue();
        assertThat(access.canRead(actor("partner-intake","PARTNER"),partner)).isFalse();
        assertThat(access.canPush(actor("file-owner","OPERATOR"),partner)).isFalse();
        assertThat(access.canRead(actor("operator","OPERATOR"),partner)).isTrue();
    }

    private static UsernamePasswordAuthenticationToken actor(String subject,String role) {
        return new UsernamePasswordAuthenticationToken(subject,"",List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }
}
