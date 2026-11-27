package com.example.videoapi.security;

import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/** The caller, as seen by the service layer. Admins see every video; users only their own. */
public record AuthenticatedUser(String username, boolean admin) {

    public static AuthenticatedUser from(Authentication authentication) {
        Set<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        return new AuthenticatedUser(authentication.getName(), roles.contains("ROLE_ADMIN"));
    }

    public boolean canAccess(String owner) {
        return admin || username.equals(owner);
    }
}
