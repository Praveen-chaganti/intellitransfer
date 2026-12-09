package com.intellitransfer.registration;

import com.intellitransfer.schema.FileSchema;
import com.intellitransfer.transfer.TransferDirection;
import java.util.List;
import java.util.UUID;

record Draft(
        UUID id,
        String name,
        UUID participantId,
        List<String> destinations,
        List<UUID> destinationEndpointIds,
        List<String> fields,
        String status,
        int version,
        FileSchema candidateSchema,
        Integer activeVersion,
        TransferDirection direction
) {}
