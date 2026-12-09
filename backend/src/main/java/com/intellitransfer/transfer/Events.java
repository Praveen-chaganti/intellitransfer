package com.intellitransfer.transfer;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.intellitransfer.security.Access;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

@Component
public class Events {
    private final JdbcClient jdbc;
    private final Access access;

    Events(JdbcClient jdbc, Access access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public void audit(String actor, String action, UUID participant, Object entity, String detail) {
        jdbc.sql("""
                INSERT INTO audit_event(actor,action,participant_id,entity,detail)
                VALUES (:actor,:action,:participant,:entity,:detail)
                """).param("actor",actor).param("action",action).param("participant",participant)
                .param("entity",entity.toString()).param("detail",detail).update();
    }

    void notify(UUID participant, String eventKey, String message) {
        jdbc.sql("""
                INSERT INTO notification(id,participant_id,event_key,message) VALUES(:id,:participant,:key,:message)
                ON CONFLICT (event_key) DO NOTHING
                """).param("id",UUID.randomUUID()).param("participant",participant)
                .param("key",eventKey).param("message",message).update();
    }

    record Audit(long id, OffsetDateTime at, String actor, String action, String entity, String detail) {}
    record Notice(UUID id, OffsetDateTime createdAt, OffsetDateTime readAt, String message) {}

    List<Audit> audit(Authentication actor) {
        access.requireAny(actor, "ADMIN","OPERATOR","OWNER","VIEWER");
        return jdbc.sql("""
                SELECT e.id,e.at,e.actor,e.action,e.entity,e.detail FROM audit_event e
                LEFT JOIN participant p ON p.id=e.participant_id
                WHERE :global OR p.owner_subject=:actor ORDER BY e.id DESC LIMIT 250
                """).param("global", global(actor)).param("actor",actor.getName()).query(Audit.class).list();
    }

    List<Notice> notices(Authentication actor) {
        access.requireAny(actor, "ADMIN","OPERATOR","OWNER","VIEWER");
        return jdbc.sql("""
                SELECT n.id,n.created_at,n.read_at,n.message FROM notification n JOIN participant p ON p.id=n.participant_id
                WHERE :global OR p.owner_subject=:actor ORDER BY n.created_at DESC,n.id LIMIT 250
                """).param("global",global(actor)).param("actor",actor.getName()).query(Notice.class).list();
    }

    void acknowledge(Authentication actor, UUID id) {
        access.requireAny(actor, "ADMIN","OWNER");
        if (jdbc.sql("""
                UPDATE notification n SET read_at=COALESCE(read_at,now()) FROM participant p
                WHERE n.id=:id AND p.id=n.participant_id AND (:admin OR p.owner_subject=:actor)
                """).param("id",id).param("admin",access.has(actor,"ADMIN")).param("actor",actor.getName()).update()==0) {
            throw Access.notFound();
        }
    }

    private boolean global(Authentication actor) {
        return access.has(actor,"ADMIN") || access.has(actor,"OPERATOR");
    }
}
