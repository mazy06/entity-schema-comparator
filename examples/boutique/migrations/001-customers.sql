--liquibase formatted sql

--changeset alice:001
CREATE TABLE customers (
    id BIGSERIAL PRIMARY KEY,
    email VARCHAR(100) NOT NULL UNIQUE,
    fullname VARCHAR(255),
    birth_date DATE,
    newsletter BOOLEAN,
    street VARCHAR(255),
    city VARCHAR(255),
    zip_code VARCHAR(10)
);
