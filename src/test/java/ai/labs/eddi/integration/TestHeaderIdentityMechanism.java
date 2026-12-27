/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.arc.properties.IfBuildProperty;
import io.quarkus.security.identity.IdentityProviderManager;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.request.AuthenticationRequest;
import io.quarkus.security.runtime.QuarkusPrincipal;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.vertx.http.runtime.security.ChallengeData;
import io.quarkus.vertx.http.runtime.security.HttpAuthenticationMechanism;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Set;

/**
 * Test-only sign-in: the caller and its roles are read from two request
 * headers. It stands in for the identity provider in tests that need several
 * accounts with different roles and no Keycloak.
 * <p>
 * The bean exists only in an application built with
 * {@code eddi.test.header-identity=true}, which
 * {@link HeaderIdentityTestProfile} sets; every other test application is built
 * without it.
 */
@ApplicationScoped
@IfBuildProperty(name = "eddi.test.header-identity", stringValue = "true")
public class TestHeaderIdentityMechanism implements HttpAuthenticationMechanism {

    public static final String USER_HEADER = "X-Test-User";
    public static final String ROLES_HEADER = "X-Test-Roles";

    @Override
    public Uni<SecurityIdentity> authenticate(RoutingContext context, IdentityProviderManager identityProviderManager) {
        String user = context.request().getHeader(USER_HEADER);
        if (user == null || user.isBlank()) {
            return Uni.createFrom().nullItem();
        }
        QuarkusSecurityIdentity.Builder identity = QuarkusSecurityIdentity.builder().setPrincipal(new QuarkusPrincipal(user));
        String roles = context.request().getHeader(ROLES_HEADER);
        if (roles != null) {
            for (String role : roles.split(",")) {
                if (!role.isBlank()) {
                    identity.addRole(role.trim());
                }
            }
        }
        return Uni.createFrom().item(identity.build());
    }

    @Override
    public Uni<ChallengeData> getChallenge(RoutingContext context) {
        return Uni.createFrom().item(new ChallengeData(401, null, null));
    }

    @Override
    public Set<Class<? extends AuthenticationRequest>> getCredentialTypes() {
        return Set.of();
    }
}
