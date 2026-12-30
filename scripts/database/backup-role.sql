-- Administrator, once per dedicated cluster, in the migrated source database.
-- Assign a separate secret interactively with psql's \password nextsitrep_backup.
BEGIN;
CREATE ROLE nextsitrep_backup LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
GRANT CONNECT ON DATABASE :"DBNAME" TO nextsitrep_backup;
GRANT USAGE ON SCHEMA public TO nextsitrep_backup;
GRANT SELECT ON public.users, public.saved_resources, public.flyway_schema_history TO nextsitrep_backup;
COMMIT;
