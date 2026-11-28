# The MySQL entrypoint sources this file during test-volume initialization.
for test_value in "$PAYOUT_TEST_APP_PASSWORD" "$PAYOUT_TEST_OBSERVER_PASSWORD" "$PAYOUT_TEST_INSTANCE_TOKEN"; do
    if [[ ! "$test_value" =~ ^[a-f0-9]{64}$ ]]; then
        mysql_error 'Test credentials and instance token must each be 64 lowercase hexadecimal characters'
    fi
done
if [[ "$PAYOUT_TEST_APP_PASSWORD" == "$PAYOUT_TEST_OBSERVER_PASSWORD" ]]; then
    mysql_error 'Use different passwords for the test application and observer'
fi
unset test_value

docker_process_sql <<SQL
CREATE DATABASE event_payout_test_guard;
CREATE TABLE event_payout_test_guard.instance_identity (
    token CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO event_payout_test_guard.instance_identity VALUES ('${PAYOUT_TEST_INSTANCE_TOKEN}');

CREATE USER 'payout_test_app'@'%' IDENTIFIED BY '${PAYOUT_TEST_APP_PASSWORD}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, REFERENCES, INDEX, ALTER
    ON event_payout_test.* TO 'payout_test_app'@'%';
GRANT SELECT ON event_payout_test_guard.instance_identity TO 'payout_test_app'@'%';

CREATE USER 'payout_test_observer'@'%' IDENTIFIED BY '${PAYOUT_TEST_OBSERVER_PASSWORD}';
GRANT SELECT ON event_payout_test_guard.instance_identity TO 'payout_test_observer'@'%';
GRANT SELECT ON performance_schema.data_lock_waits TO 'payout_test_observer'@'%';
GRANT SELECT ON performance_schema.data_locks TO 'payout_test_observer'@'%';
GRANT SELECT ON performance_schema.threads TO 'payout_test_observer'@'%';
GRANT SELECT ON performance_schema.events_statements_history TO 'payout_test_observer'@'%';
GRANT SELECT ON performance_schema.events_errors_summary_global_by_error TO 'payout_test_observer'@'%';
SQL
