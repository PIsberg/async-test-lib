--liquibase formatted sql

--changeset probe:1
create table ledger(step int);
insert into ledger values(1);

--changeset probe:2
insert into ledger values(2);

--changeset probe:3
insert into ledger values(3);

--changeset probe:4
insert into ledger values(4);
