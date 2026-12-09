-- OIDC identities are keyed by the full issuer URI and subject. Use the same
-- issuer capacity as the employee identity invitation that creates the identity.
ALTER TABLE user_identity
    ALTER COLUMN auth_provider TYPE varchar(255);
