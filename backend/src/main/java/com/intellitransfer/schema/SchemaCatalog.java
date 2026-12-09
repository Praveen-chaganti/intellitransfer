package com.intellitransfer.schema;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellitransfer.security.Access;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class SchemaCatalog {
    private static final String VERSION_COLUMNS = "v.schema_id AS id,v.version,v.definition::text AS definition,v.created_by,v.created_at";
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Access access;

    SchemaCatalog(JdbcClient jdbc, ObjectMapper json, Access access) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
    }

    record Summary(UUID id, String name, String format, int version, String ownerSubject, OffsetDateTime updatedAt) {}
    record Version(UUID id, int version, SchemaDefinition definition, String createdBy, OffsetDateTime createdAt) {}
    record Entry(UUID id, String ownerSubject, int currentVersion) {}
    record Row(UUID id, int version, String definition, String createdBy, OffsetDateTime createdAt) {}

    List<Summary> list(Authentication actor) {
        access.requireAny(actor,"ADMIN","OWNER","OPERATOR","VIEWER");
        return jdbc.sql("""
                SELECT d.id,v.definition->>'name' AS name,v.definition->>'format' AS format,
                       d.current_version AS version,d.owner_subject,d.updated_at
                FROM schema_document d JOIN schema_document_version v
                  ON d.id=v.schema_id AND d.current_version=v.version
                WHERE :all OR d.owner_subject=:subject
                ORDER BY d.updated_at DESC,d.id LIMIT 250
                """).param("all", global(actor)).param("subject",actor.getName()).query(Summary.class).list();
    }

    List<Version> versions(Authentication actor, UUID id) {
        read(actor,id);
        return jdbc.sql("SELECT " + VERSION_COLUMNS + " " + """
                FROM schema_document_version v WHERE v.schema_id=:id ORDER BY v.version DESC
                """).param("id",id).query(Row.class).list().stream().map(this::version).toList();
    }

    Version getVersion(Authentication actor, UUID id, int version) {
        read(actor,id);
        return jdbc.sql("SELECT " + VERSION_COLUMNS + " FROM schema_document_version v WHERE v.schema_id=:id AND v.version=:version")
                .param("id",id).param("version",version).query(Row.class).optional().map(this::version)
                .orElseThrow(Access::notFound);
    }

    @Transactional
    public Version create(Authentication actor, SchemaDefinition definition) {
        access.requireAny(actor,"ADMIN","OWNER");
        String encoded = encode(definition);
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO schema_document(id,owner_subject,current_version) VALUES(:id,:subject,1)")
                .param("id",id).param("subject",actor.getName()).update();
        return insert(id,1,encoded,actor.getName());
    }

    @Transactional
    public Version revise(Authentication actor, UUID id, int baseVersion, SchemaDefinition definition) {
        access.requireAny(actor,"ADMIN","OWNER");
        Entry entry = read(actor,id);
        if (!access.has(actor,"ADMIN") && !actor.getName().equals(entry.ownerSubject())) throw Access.forbidden();
        String encoded = encode(definition);
        int updated = jdbc.sql("""
                UPDATE schema_document SET current_version=current_version+1,updated_at=now()
                WHERE id=:id AND current_version=:base
                """).param("id",id).param("base",baseVersion).update();
        if (updated == 0) throw Access.conflict("This schema has a newer version. Load it before saving a revision.");
        return insert(id,baseVersion+1,encoded,actor.getName());
    }

    private Entry read(Authentication actor, UUID id) {
        access.requireAny(actor,"ADMIN","OWNER","OPERATOR","VIEWER");
        return jdbc.sql("""
                SELECT id,owner_subject,current_version FROM schema_document
                WHERE id=:id AND (:all OR owner_subject=:subject)
                """).param("id",id).param("all",global(actor)).param("subject",actor.getName())
                .query(Entry.class).optional().orElseThrow(Access::notFound);
    }

    private boolean global(Authentication actor) {
        return access.has(actor,"ADMIN") || access.has(actor,"OPERATOR");
    }

    private Version insert(UUID id, int version, String encoded, String actor) {
        return version(jdbc.sql("""
                INSERT INTO schema_document_version AS v (schema_id,version,definition,created_by)
                VALUES(:id,:version,CAST(:definition AS jsonb),:actor) RETURNING
                """ + VERSION_COLUMNS).param("id",id).param("version",version).param("definition",encoded)
                .param("actor",actor).query(Row.class).single());
    }

    private String encode(SchemaDefinition definition) {
        if (definition == null) throw Access.invalid("Provide a schema definition.");
        try {
            definition.check();
            return json.writeValueAsString(definition);
        } catch (IllegalArgumentException error) {
            throw Access.invalid(error.getMessage());
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Schema could not be stored.",error);
        }
    }

    private Version version(Row row) {
        try {
            return new Version(row.id(),row.version(),json.readValue(row.definition(),SchemaDefinition.class),
                    row.createdBy(),row.createdAt());
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Stored schema definition is invalid.",error);
        }
    }
}
