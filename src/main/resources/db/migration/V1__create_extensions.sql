/*
 * V1__create_extensions.sql
 *
 * pgcrypto: Used for gen_random_uuid() to generate UUID primary keys.
 * vector: Used for pgvector to store and search merchant name embeddings.
 * timescaledb: Used for efficient time-series storage and querying of transactions.
 */

CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS timescaledb;
