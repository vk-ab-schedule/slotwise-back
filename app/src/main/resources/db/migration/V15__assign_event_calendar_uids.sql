alter table slotwise.event
    add column calendar_uid uuid not null default gen_random_uuid();

create unique index ux_event_calendar_uid on slotwise.event (calendar_uid);
