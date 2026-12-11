create table api_clients (
	id bigint generated always as identity primary key,
	username text not null unique,
	password_hash text not null,
	merchant_id bigint not null references merchants (id),
	can_close boolean not null
);
