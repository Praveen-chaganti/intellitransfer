package com.intellitransfer.registration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellitransfer.schema.FileSchema;
import com.intellitransfer.transfer.TransferDirection;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class RegistrationStore {
    private static final String DRAFTS = """
            SELECT registration.id, registration.participant_id, revision.version, revision.name,
                   revision.destinations, revision.fields, revision.candidate_schema, registration.active_version, registration.direction,
                   COALESCE(
                       (SELECT array_agg(route.endpoint_id ORDER BY pick.position NULLS LAST, route.endpoint_id)
                        FROM contract_route route LEFT JOIN draft_destination pick
                          USING (registration_id, version, endpoint_id)
                        WHERE route.registration_id=registration.id AND route.version=revision.version),
                       ARRAY(SELECT pick.endpoint_id FROM draft_destination pick
                             WHERE pick.registration_id=registration.id AND pick.version=revision.version
                             ORDER BY pick.position)
                   )::text[] AS destination_endpoint_ids,
                   CASE WHEN registration.active_version=revision.version THEN 'ACTIVE' ELSE revision.status END AS status
            FROM file_registration registration
            JOIN file_registration_version revision ON revision.registration_id = registration.id
            """;

    private final RowMapper<Draft> draftMapper = (row, index) -> new Draft(
            row.getObject("id", UUID.class),
            row.getString("name"),
            row.getObject("participant_id", UUID.class),
            List.of((String[]) row.getArray("destinations").getArray()),
            Arrays.stream((String[]) row.getArray("destination_endpoint_ids").getArray()).map(UUID::fromString).toList(),
            List.of((String[]) row.getArray("fields").getArray()),
            row.getString("status"),
            row.getInt("version"),
            decode(row.getString("candidate_schema")),
            row.getObject("active_version",Integer.class),
            Optional.ofNullable(row.getString("direction")).map(TransferDirection::valueOf).orElse(null)
    );

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    record Destinations(List<String> names, List<UUID> endpointIds) {}

    RegistrationStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    List<Participant> participants() {
        return jdbc.sql("""
                SELECT id, name, owner, type, owner_subject, intake_subject, contact_email
                FROM participant ORDER BY created_at, id
                """)
                .query(Participant.class)
                .list();
    }

    Participant addParticipant(String name, String owner, String type, String subject, String intake, String email) {
        return jdbc.sql("""
                        INSERT INTO participant (id, name, owner, type, owner_subject, intake_subject, contact_email)
                        VALUES (:id, :name, :owner, :type, :subject, :intake, :email)
                        RETURNING id, name, owner, type, owner_subject, intake_subject, contact_email
                        """)
                .param("id", UUID.randomUUID())
                .param("name", name)
                .param("owner", owner)
                .param("type", type)
                .param("subject", subject)
                .param("intake", intake)
                .param("email", email)
                .query(Participant.class)
                .single();
    }

    List<Draft> drafts() {
        return jdbc.sql(DRAFTS + """
                        WHERE revision.version = registration.current_version
                        ORDER BY registration.created_at DESC, registration.id
                        """)
                .query(draftMapper)
                .list();
    }

    List<Draft> versions(UUID id) {
        return jdbc.sql(DRAFTS + """
                        WHERE registration.id = :id
                        ORDER BY revision.version DESC
                        """)
                .param("id", id)
                .query(draftMapper)
                .list();
    }

    boolean hasDraft(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM file_registration WHERE id = :id)")
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    TransferDirection direction(UUID id) {
        return jdbc.sql("SELECT direction FROM file_registration WHERE id=:id")
                .param("id", id).query(String.class).optional().map(TransferDirection::valueOf).orElse(null);
    }

    @Transactional
    public Optional<Draft> addDraft(String name, UUID participantId, Destinations destinations, List<String> fields,
                                    FileSchema candidate, TransferDirection direction) {
        UUID id = UUID.randomUUID();
        int created = jdbc.sql("""
                        INSERT INTO file_registration (id, participant_id, current_version, direction)
                        SELECT :id, id, 1, :direction FROM participant WHERE id = :participantId
                        """)
                .param("id", id)
                .param("participantId", participantId)
                .param("direction", direction == null ? null : direction.name())
                .update();
        if (created == 0) {
            return Optional.empty();
        }
        return Optional.of(insertVersion(id, participantId, 1, name, destinations, fields, candidate, direction));
    }

    @Transactional
    public Optional<Draft> addVersion(
            UUID id, int baseVersion, String name, Destinations destinations, List<String> fields, FileSchema candidate,
            TransferDirection direction
    ) {
        // PostgreSQL rechecks the expected version after waiting for a concurrent update.
        Optional<UUID> participantId = jdbc.sql("""
                        UPDATE file_registration
                        SET current_version = current_version + 1
                        WHERE id = :id AND current_version = :baseVersion
                        RETURNING participant_id
                        """)
                .param("id", id)
                .param("baseVersion", baseVersion)
                .query(UUID.class)
                .optional();
        return participantId.map(source -> insertVersion(id, source, baseVersion + 1, name, destinations, fields, candidate, direction));
    }

    private Draft insertVersion(
            UUID id, UUID participantId, int version, String name, Destinations destinations, List<String> fields, FileSchema candidate,
            TransferDirection direction
    ) {
        jdbc.sql("""
                        INSERT INTO file_registration_version (registration_id, version, name, destinations, fields, candidate_schema)
                        VALUES (:id, :version, :name, :destinations, :fields, CAST(:candidate AS jsonb))
                        """)
                .param("id", id)
                .param("version", version)
                .param("name", name)
                .param("destinations", new SqlArrayValue("text", destinations.names().toArray()))
                .param("fields", new SqlArrayValue("text", fields.toArray()))
                .param("candidate", candidate == null ? null : encode(candidate))
                .update();
        for (int index = 0; index < destinations.endpointIds().size(); index++) {
            jdbc.sql("""
                    INSERT INTO draft_destination (registration_id,version,endpoint_id,position)
                    VALUES (:id,:version,:endpoint,:position)
                    """).param("id",id).param("version",version).param("endpoint",destinations.endpointIds().get(index))
                    .param("position",index+1).update();
        }
        return new Draft(id, name, participantId, destinations.names(), destinations.endpointIds(), fields, "DRAFT", version,
                candidate, null, direction);
    }

    Participant assignOwner(UUID id, String ownerSubject, String intakeSubject, String contactEmail) {
        return jdbc.sql("""
                UPDATE participant SET owner_subject=:owner,intake_subject=:intake,contact_email=:email
                WHERE id=:id RETURNING id,name,owner,type,owner_subject,intake_subject,contact_email
                """).param("id",id).param("owner",ownerSubject).param("intake",intakeSubject)
                .param("email",contactEmail).query(Participant.class).optional()
                .orElseThrow(com.intellitransfer.security.Access::notFound);
    }

    private FileSchema decode(String candidate) {
        if (candidate == null) return null;
        try { return json.readValue(candidate,FileSchema.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Stored schema candidate is invalid.",error); }
    }

    private String encode(FileSchema candidate) {
        try { return json.writeValueAsString(candidate); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Invalid schema candidate.",error); }
    }
}
