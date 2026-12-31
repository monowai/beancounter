-- Whether a sign-in has shown the user's email address to be confirmed. NULL until the
-- user next signs in; once true it stays true. Shown to administrators beside the user.
ALTER TABLE user_activity ADD COLUMN IF NOT EXISTS email_confirmed BOOLEAN;
