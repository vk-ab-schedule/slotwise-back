alter table slotwise.change_request
    drop constraint change_request_planning_session_id_requester_id_fkey,
    add foreign key (planning_session_id) references slotwise.planning_session (id),
    add foreign key (requester_id) references slotwise.account (id);
