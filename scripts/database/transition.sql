-- Existing, quiesced, dedicated PG15 database only. Run in psql after an
-- independently verified restore. No passwords or data changes in this script.
\set ON_ERROR_STOP on
BEGIN;
SELECT current_database() = :'database'
   AND current_user='postgres'
   AND (SELECT system_identifier::text FROM pg_control_system())=:'cluster'
   AND :'approval' = 'transition-' || :'cluster' || '-' || :'database'
   AND :'digest' ~ '^[a-f0-9]{64}$'
   AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid())
   AND (SELECT array_agg(tablename::text ORDER BY tablename) FROM pg_tables WHERE schemaname='public')
       = ARRAY['flyway_schema_history','saved_resources','users']
   AND NOT EXISTS (SELECT FROM pg_tables WHERE schemaname='public' AND tableowner<>'postgres')
   AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname IN
       ('nextsitrep_runtime','nextsitrep_migrator','nextsitrep_backup'))
   AND NOT EXISTS (SELECT FROM flyway_schema_history WHERE NOT success)
   AND (SELECT count(*) FROM flyway_schema_history WHERE success)>0 AS approved
\gset
\if :approved
LOCK TABLE public.users, public.saved_resources, public.flyway_schema_history IN ACCESS EXCLUSIVE MODE NOWAIT;
-- Include the reviewed T15/T19 grants in the same transaction via release.py.
-- PROVISION
ALTER TABLE public.users OWNER TO nextsitrep_migrator;
ALTER TABLE public.saved_resources OWNER TO nextsitrep_migrator;
ALTER TABLE public.flyway_schema_history OWNER TO nextsitrep_migrator;
REVOKE ALL ON public.users, public.saved_resources, public.flyway_schema_history FROM PUBLIC;
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_class c WHERE c.relnamespace='public'::regnamespace AND c.relkind='r'
      AND (EXISTS (SELECT FROM aclexplode(c.relacl) a WHERE a.grantee<>c.relowner)
           OR EXISTS (SELECT FROM pg_attribute WHERE attrelid=c.oid AND attacl IS NOT NULL))
  ) OR EXISTS (
    SELECT FROM pg_namespace n, LATERAL aclexplode(n.nspacl) a
    WHERE n.nspname='public' AND a.grantee NOT IN
        (n.nspowner,'nextsitrep_migrator'::regrole,'nextsitrep_runtime'::regrole)
  ) THEN RAISE EXCEPTION 'Unreviewed grants require manual review'; END IF;
END $$;
-- BACKUP
COMMIT;
\else
ROLLBACK;
DO $$ BEGIN RAISE EXCEPTION 'Legacy transition refused'; END $$;
\endif
