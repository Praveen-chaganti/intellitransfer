package com.intellitransfer.registration;

import java.util.UUID;

record Participant(UUID id, String name, String owner, String type, String ownerSubject, String intakeSubject, String contactEmail) {}
