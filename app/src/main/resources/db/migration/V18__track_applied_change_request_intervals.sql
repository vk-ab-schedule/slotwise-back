-- Keep only organizer-approved periods for participants who have not submitted their calendar.
create table slotwise.applied_change_request_interval
(
    request_id          bigint      not null references slotwise.change_request (id) on delete cascade,
    planning_session_id bigint      not null,
    account_id          bigint      not null,
    starts_at           timestamptz not null,
    ends_at             timestamptz not null,
    primary key (request_id, starts_at),
    foreign key (planning_session_id, account_id)
        references slotwise.session_participant (planning_session_id, account_id) on delete cascade,
    check (starts_at < ends_at)
);

create index ix_applied_change_request_interval_participant
    on slotwise.applied_change_request_interval (planning_session_id, account_id);
