package com.example.ledger.dto;

import com.example.ledger.domain.AppUser;
import com.example.ledger.domain.UserRole;

public record UserInfo(Long id, String username, String email, UserRole role) {

    public static UserInfo from(AppUser user) {
        return new UserInfo(user.getId(), user.getUsername(), user.getEmail(), user.getRole());
    }
}
