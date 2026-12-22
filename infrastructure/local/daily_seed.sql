BEGIN;

INSERT INTO organization (id, organization_code, legal_name, display_name, organization_type, status, created_at, version)
VALUES (:'organization', 'DESIGN-LAB', 'HILTECH Design Lab', 'HILTECH Design Lab', 'HILTECH', 'ACTIVE', now(), 1)
ON CONFLICT (id) DO NOTHING;

INSERT INTO user_identity (id, auth_provider, auth_subject, status, primary_organization_id, created_at, version)
VALUES
    (:'designer', :'issuer', :'designer_subject', 'ACTIVE', :'organization', now(), 1),
    (:'viewer', :'issuer', :'viewer_subject', 'ACTIVE', :'organization', now(), 1)
ON CONFLICT (id) DO NOTHING;

INSERT INTO organization_membership (id, organization_id, user_identity_id, membership_type, role_label, state, valid_from, version)
VALUES
    ('6c155386-190e-4abe-92e1-736733cd2a54', :'organization', :'designer', 'EMPLOYEE', 'DESIGN', 'ACTIVE', now(), 1),
    ('fb154b84-7603-450f-be87-76b05bf7a894', :'organization', :'viewer', 'EMPLOYEE', 'VIEWER', 'ACTIVE', now(), 1)
ON CONFLICT (id) DO NOTHING;

-- A stale or different issuer, subject or membership must never be overwritten.
CREATE TEMP TABLE daily_seed_scope (valid boolean NOT NULL CHECK (valid)) ON COMMIT DROP;
INSERT INTO daily_seed_scope
SELECT EXISTS (SELECT FROM organization WHERE id = :'organization' AND organization_code = 'DESIGN-LAB'
    AND organization_type = 'HILTECH' AND status = 'ACTIVE')
    AND (SELECT count(*) = 2 FROM user_identity u JOIN organization_membership m
        ON m.user_identity_id = u.id AND m.organization_id = :'organization'
        WHERE u.primary_organization_id = :'organization' AND u.auth_provider = :'issuer' AND u.status = 'ACTIVE'
          AND (u.id, u.auth_subject) IN ((:'designer'::uuid, :'designer_subject'), (:'viewer'::uuid, :'viewer_subject'))
          AND m.membership_type = 'EMPLOYEE' AND m.state = 'ACTIVE'
          AND m.valid_from <= now() AND (m.valid_until IS NULL OR m.valid_until > now()));

COMMIT;
