-- Email and display name are stored as Vault Transit ciphertexts (ADR 18): "vault:v<key version>:"
-- and the base64 of nonce, ciphertext and tag. That is about 4/3 of the plaintext plus 50
-- characters, so the columns widen; the application, not the database, enforces the plaintext
-- limits (254 and 100 characters).
ALTER TABLE customers ALTER COLUMN email TYPE VARCHAR(512);
ALTER TABLE customers ALTER COLUMN display_name TYPE VARCHAR(512);
