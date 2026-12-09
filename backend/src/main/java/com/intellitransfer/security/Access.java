package com.intellitransfer.security;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class Access {
    private final JdbcClient jdbc;

    public Access(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Scope(UUID id, String type, String ownerSubject, String intakeSubject) {}

    public Scope participant(UUID id) {
        return jdbc.sql("SELECT id, type, owner_subject, intake_subject FROM participant WHERE id=:id")
                .param("id", id).query(Scope.class).optional().orElseThrow(Access::notFound);
    }

    public Scope registration(UUID id) {
        return jdbc.sql("""
                SELECT p.id, p.type, p.owner_subject, p.intake_subject FROM file_registration f
                JOIN participant p ON p.id=f.participant_id WHERE f.id=:id
                """).param("id", id).query(Scope.class).optional().orElseThrow(Access::notFound);
    }

    public Scope readRegistration(Authentication actor, UUID id) {
        Scope scope = registration(id);
        if (!canRead(actor, scope)) throw notFound();
        return scope;
    }

    public Scope ownRegistration(Authentication actor, UUID id) {
        Scope scope = readRegistration(actor, id);
        requireOwn(actor, scope);
        return scope;
    }

    public void requireOwn(Authentication actor, Scope scope) {
        if (!owns(actor, scope)) throw forbidden();
    }

    public void requireAny(Authentication actor, String... roles) {
        for (String role : roles) if (has(actor, role)) return;
        throw forbidden();
    }

    public boolean owns(Authentication actor, Scope scope) {
        return has(actor, "ADMIN") || has(actor, "OWNER") && actor.getName().equals(scope.ownerSubject());
    }

    public boolean canRead(Authentication actor, Scope scope) {
        return owns(actor, scope) || has(actor, "OPERATOR")
                || has(actor, "VIEWER") && actor.getName().equals(scope.ownerSubject());
    }

    public boolean canPush(Authentication actor, Scope scope) {
        return owns(actor, scope) || has(actor, "PARTNER") && actor.getName().equals(scope.intakeSubject());
    }

    public boolean has(Authentication actor, String role) {
        return actor != null && actor.getAuthorities().stream().anyMatch(authority -> authority.getAuthority().equals("ROLE_" + role));
    }

    public static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have permission for this action.");
    }

    public static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Resource was not found.");
    }

    public static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    public static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
