--liquibase formatted sql

--changeset asyncfindings:1
create table ledger(step int);
insert into ledger values(1);

--changeset asyncfindings:2
insert into ledger values(2);

--changeset asyncfindings:3
insert into ledger values(3);
