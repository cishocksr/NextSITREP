-- Once per dedicated cluster, as the administrator. Set distinct login passwords
-- separately via psql's interactive \password command or a secret manager.
BEGIN;
CREATE ROLE nextsitrep_migrator LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE nextsitrep_runtime LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
COMMIT;
