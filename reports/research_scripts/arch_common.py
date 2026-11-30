"""Shared helpers for the arch (archive) research scripts.

Rules: only ever connects to the mithron_dev database (hard check); reads the DB login from the project .env
(never prints it); research data lives in schema arch and is never written to mithron_prod.
"""
import os
import re
import psycopg

PROJECT_ENV = r"D:\projects\market-scanner\.env"
DATA_DIR = r"D:\projects\research-data"
DB_NAME = "mithron_dev"


def _env_value(key):
    with open(PROJECT_ENV, encoding="utf-8") as fh:
        for line in fh:
            if line.startswith(key + "="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    raise RuntimeError(key + " not found in project .env")


def connect():
    conn = psycopg.connect(host="localhost", port=5432, dbname=DB_NAME,
                           user=_env_value("DB_USERNAME"), password=_env_value("DB_PASSWORD"))
    with conn.cursor() as cur:
        cur.execute("select current_database()")
        name = cur.fetchone()[0]
    conn.commit()
    if name != DB_NAME:
        conn.close()
        raise RuntimeError("refusing to run: connected to " + name + " instead of " + DB_NAME)
    return conn


def ensure_dir(path):
    os.makedirs(path, exist_ok=True)
    return path


def log(msg):
    print(msg, flush=True)
