package com.intellitransfer.registration;

import com.intellitransfer.security.Access;
import com.intellitransfer.schema.FileSchema;
import com.intellitransfer.transfer.EndpointCatalog;
import com.intellitransfer.transfer.Events;
import com.intellitransfer.transfer.TransferDirection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.HashSet;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api")
class RegistrationController {
    private final RegistrationStore store;
    private final Access access;
    private final Events events;
    private final EndpointCatalog endpoints;

    RegistrationController(RegistrationStore store, Access access, Events events, EndpointCatalog endpoints) {
        this.store = store;
        this.access = access;
        this.events = events;
        this.endpoints = endpoints;
    }

    @GetMapping("/participants")
    List<Participant> participants(Authentication actor) {
        return store.participants().stream().filter(p -> access.canRead(actor, scope(p))).toList();
    }

    @PostMapping("/participants")
    @Transactional
    public Participant addParticipant(Authentication actor, @Valid @RequestBody NewParticipant request) {
        access.requireAny(actor, "ADMIN", "OWNER");
        String subject = request.ownerSubject() == null || request.ownerSubject().isBlank()
                ? actor.getName() : request.ownerSubject().strip();
        if (!subject.equals(actor.getName()) && !access.has(actor, "ADMIN")) throw Access.forbidden();
        if (request.intakeSubject() != null && !request.intakeSubject().isBlank()) access.requireAny(actor, "ADMIN");
        var created = store.addParticipant(request.name().strip(), request.owner().strip(), request.type(), subject,
                request.intakeSubject(), request.contactEmail());
        events.audit(actor.getName(), "PARTICIPANT_CREATED", created.id(), created.id(), "Participant registered.");
        return created;
    }

    @GetMapping("/drafts")
    List<Draft> drafts(Authentication actor) {
        var visible = participants(actor).stream().map(Participant::id).collect(Collectors.toSet());
        return store.drafts().stream().filter(draft -> visible.contains(draft.participantId())).toList();
    }

    @PostMapping("/drafts")
    @Transactional
    public Draft addDraft(Authentication actor, @Valid @RequestBody NewDraft request) {
        Access.Scope participant = access.participant(request.participantId());
        access.requireOwn(actor, participant);
        var direction = request.direction();
        if (direction != null) direction.requireSource(participant.type());
        checkCandidate(request.candidateSchema(),request.fields());
        var destinations = destinations(request.destinationEndpointIds(),request.destinations(),direction);
        var draft = store.addDraft(request.name(), request.participantId(), destinations, request.fields(),request.candidateSchema(),direction)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose an existing participant."));
        events.audit(actor.getName(), "DRAFT_CREATED", participant.id(), draft.id(), "Version 1 created.");
        return draft;
    }

    @GetMapping("/drafts/{id}/versions")
    List<Draft> versions(Authentication actor, @PathVariable UUID id) {
        access.readRegistration(actor, id);
        List<Draft> versions = store.versions(id);
        if (versions.isEmpty()) {
            throw draftNotFound();
        }
        return versions;
    }

    @PostMapping("/drafts/{id}/versions")
    @Transactional
    public Draft addVersion(Authentication actor, @PathVariable UUID id, @Valid @RequestBody NewVersion request) {
        var scope = access.ownRegistration(actor, id);
        var direction = store.direction(id);
        checkCandidate(request.candidateSchema(),request.fields());
        var destinations = destinations(request.destinationEndpointIds(),request.destinations(),direction);
        var draft = store.addVersion(id, request.baseVersion(), request.name(), destinations, request.fields(),request.candidateSchema(),direction)
                .orElseThrow(() -> {
                    if (!store.hasDraft(id)) {
                        return draftNotFound();
                    }
                    return new ResponseStatusException(
                            HttpStatus.CONFLICT,
                            "A newer draft exists. Open the latest version and reapply your changes."
                    );
                });
        events.audit(actor.getName(), "DRAFT_REVISED", scope.id(), id, "Version " + draft.version() + " created.");
        return draft;
    }

    @PostMapping("/participants/{id}/ownership")
    @Transactional
    public Participant assignOwnership(Authentication actor, @PathVariable UUID id, @Valid @RequestBody Assignment request) {
        access.requireAny(actor,"ADMIN");
        var participant = store.assignOwner(id,request.ownerSubject(),request.intakeSubject(),request.contactEmail());
        events.audit(actor.getName(),"PARTICIPANT_OWNERSHIP_ASSIGNED",id,id,"Participant identity bindings updated.");
        return participant;
    }

    private static void checkCandidate(FileSchema candidate, List<String> fields) {
        if (candidate == null) return;
        try { candidate.check(); }
        catch (IllegalArgumentException error) { throw Access.invalid(error.getMessage()); }
        if (!fields.equals(candidate.fields().stream().map(FileSchema.Column::name).toList())) {
            throw Access.invalid("Draft fields must match the sample schema.");
        }
    }

    private RegistrationStore.Destinations destinations(List<UUID> selected, List<String> labels, TransferDirection direction) {
        if (selected == null) {
            if (direction != null) throw Access.invalid("Choose a destination endpoint for the To partner.");
            if (labels == null || labels.isEmpty()) throw Access.invalid("Select at least one destination.");
            return new RegistrationStore.Destinations(labels,List.of());
        }
        if (selected.isEmpty() || new HashSet<>(selected).size() != selected.size()) {
            throw Access.invalid("Select at least one destination and choose each endpoint only once.");
        }
        try {
            return new RegistrationStore.Destinations(endpoints.destinationNames(selected,direction),selected);
        } catch (ResponseStatusException error) {
            if (error.getStatusCode().equals(HttpStatus.NOT_FOUND)) throw Access.invalid("A selected destination is unavailable.");
            throw error;
        }
    }

    private static Access.Scope scope(Participant p) {
        return new Access.Scope(p.id(), p.type(), p.ownerSubject(), p.intakeSubject());
    }

    private static ResponseStatusException draftNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "File draft was not found.");
    }

    record NewParticipant(
            @NotBlank @Size(max = 200) String name,
            @NotBlank @Size(max = 200) String owner,
            @NotBlank @Pattern(regexp = "Internal|External") String type,
            @Size(max = 255) String ownerSubject,
            @Size(max = 255) String intakeSubject,
            @Email @Size(max = 254) String contactEmail
    ) {}

    record NewDraft(
            @NotBlank String name,
            @NotNull UUID participantId,
            List<@NotBlank String> destinations,
            @Size(max=32) List<@NotNull UUID> destinationEndpointIds,
            @NotEmpty List<@NotBlank String> fields,
            FileSchema candidateSchema,
            TransferDirection direction
    ) {}

    record NewVersion(
            @Positive int baseVersion,
            @NotBlank String name,
            List<@NotBlank String> destinations,
            @Size(max=32) List<@NotNull UUID> destinationEndpointIds,
            @NotEmpty List<@NotBlank String> fields,
            FileSchema candidateSchema
    ) {}

    record Assignment(@NotBlank @Size(max=255) String ownerSubject, @Size(max=255) String intakeSubject,
                      @Email @Size(max=254) String contactEmail) {}
}
