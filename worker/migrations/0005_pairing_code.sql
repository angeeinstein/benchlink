-- A pairing can also be used with a short code that is typed instead of the link
-- (docs/PROTOCOL.md section 2.1). A code can be guessed, so it stops working after a few wrong tries.

ALTER TABLE pairings ADD COLUMN code_hash TEXT;                        -- hex SHA-256 of the 8 digits
ALTER TABLE pairings ADD COLUMN code_tries INTEGER NOT NULL DEFAULT 0; -- codes tried while it was open
