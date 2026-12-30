-- psql, as the database owner, once per fresh dedicated application database.
BEGIN;
REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO nextsitrep_migrator, nextsitrep_runtime;
GRANT USAGE, CREATE ON SCHEMA public TO nextsitrep_migrator;
GRANT USAGE ON SCHEMA public TO nextsitrep_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE nextsitrep_migrator REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
COMMIT;
