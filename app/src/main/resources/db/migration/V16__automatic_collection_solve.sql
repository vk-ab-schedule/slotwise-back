alter table slotwise.planning_session
    add column automatic_solve_job_id bigint,
    add constraint fk_planning_session_automatic_solve_job
        foreign key (id, automatic_solve_job_id) references slotwise.solver_job (planning_session_id, id);

-- Closing collection may queue a second snapshot while a previous manual job finishes.
drop index slotwise.ux_solver_job_active_session;
create unique index ux_solver_job_running_session on slotwise.solver_job (planning_session_id)
    where status = 'RUNNING';
create index ix_solver_job_queued_session on slotwise.solver_job (planning_session_id, id)
    where status = 'QUEUED';

create index ix_planning_session_expired_collection on slotwise.planning_session (collection_ends_at, id)
    where collection_status <> 'CLOSED';
