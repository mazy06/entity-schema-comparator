--liquibase formatted sql

--changeset bob:003
ALTER TABLE customers ADD COLUMN loyalty_level VARCHAR(20) NOT NULL;
