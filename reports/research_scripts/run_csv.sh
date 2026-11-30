#!/bin/bash
# usage: run_csv.sh <sql-file> <out-csv>   (read-only psql, CSV without header)
cd /d/projects/market-scanner
get(){ grep -E "^$1=" .env | head -1 | cut -d= -f2- | tr -d '\r"'; }
export PGPASSWORD="$(get DB_PASSWORD)"
export PGOPTIONS='-c default_transaction_read_only=on'
"/c/Program Files/PostgreSQL/17/bin/psql.exe" -h localhost -U "$(get DB_USERNAME)" -d mithron_prod -X -At -F ',' -f "$1" > "$2"
