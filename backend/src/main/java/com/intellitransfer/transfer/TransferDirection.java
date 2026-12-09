package com.intellitransfer.transfer;

import com.intellitransfer.security.Access;

public enum TransferDirection {
    INBOUND("External", "Internal"),
    OUTBOUND("Internal", "External");

    private final String sourceType;
    private final String destinationType;

    TransferDirection(String sourceType, String destinationType) {
        this.sourceType = sourceType;
        this.destinationType = destinationType;
    }

    public void requireSource(String type) {
        if (!sourceType.equals(type)) {
            throw Access.invalid("Choose a From partner with type " + sourceType + ".");
        }
    }

    public void requireDestination(String type) {
        if (!destinationType.equals(type)) {
            throw Access.invalid("Choose a To partner with type " + destinationType + ".");
        }
    }
}
