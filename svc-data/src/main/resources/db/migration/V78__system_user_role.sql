-- Roles stored against the SystemUser, so they are the same whichever login is used.
-- granted_by is the SystemUser.id of the administrator, or of a service; it is kept
-- when that user goes, so it is not a foreign key.
CREATE TABLE IF NOT EXISTS system_user_role
(
    id             VARCHAR(36)              NOT NULL PRIMARY KEY,
    system_user_id VARCHAR(255)             NOT NULL,
    role           VARCHAR(32)              NOT NULL,
    granted_by     VARCHAR(255)             NOT NULL,
    granted_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_system_user_role UNIQUE (system_user_id, role),
    CONSTRAINT fk_system_user_role_user FOREIGN KEY (system_user_id) REFERENCES system_user (id) ON DELETE CASCADE
);
