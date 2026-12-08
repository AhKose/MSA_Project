#!/bin/sh
# Runs once, when the postgres-data volume is empty (official image entrypoint).
# One PostgreSQL server, one database + one login role per service.
# CONNECT is revoked from PUBLIC, so each role can only open its own database:
# e.g. orders_svc connecting to the inventory database fails with "permission denied".
set -eu

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  -v orders_pw="$ORDERS_DB_PASSWORD" \
  -v inventory_pw="$INVENTORY_DB_PASSWORD" \
  -v notifications_pw="$NOTIFICATIONS_DB_PASSWORD" <<'EOSQL'
CREATE ROLE orders_svc        LOGIN PASSWORD :'orders_pw'        NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE inventory_svc     LOGIN PASSWORD :'inventory_pw'     NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE notifications_svc LOGIN PASSWORD :'notifications_pw' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE DATABASE orders        OWNER orders_svc;
CREATE DATABASE inventory     OWNER inventory_svc;
CREATE DATABASE notifications OWNER notifications_svc;

REVOKE ALL ON DATABASE orders        FROM PUBLIC;
REVOKE ALL ON DATABASE inventory     FROM PUBLIC;
REVOKE ALL ON DATABASE notifications FROM PUBLIC;

-- The maintenance database is not for services either.
REVOKE CONNECT ON DATABASE postgres FROM PUBLIC;

\connect orders
REVOKE ALL ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO orders_svc;

\connect inventory
REVOKE ALL ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO inventory_svc;

\connect notifications
REVOKE ALL ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO notifications_svc;
EOSQL
