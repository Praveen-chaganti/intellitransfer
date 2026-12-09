package com.intellitransfer.security;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SessionController {
    private final String login;

    SessionController(@Value("${intellitransfer.local}") boolean local) {
        login = local ? "/login" : "/oauth2/authorization/enterprise";
    }

    @GetMapping("/api/session")
    Session session(Authentication actor, CsrfToken csrf) {
        return new Session(actor == null ? null : actor.getName(), login, csrf == null ? null : csrf.getToken(),
                actor == null ? List.of() : actor.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
    }

    record Session(String subject, String loginUrl, String csrfToken, List<String> roles) {}
}
