package com.venfit.backend.common;

import java.util.Set;

public record CurrentUser(String empNo, Set<Role> roles) {

    public enum Role {
        REQUESTER,
        BUYER,
        ADMIN,
        OPERATOR
    }
}
