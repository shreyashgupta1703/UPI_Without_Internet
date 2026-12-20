package com.demo.upimesh.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;

/** The ledger contract on H2 (dev/test database). */
class LedgerContractH2Test extends AbstractLedgerContract {

    private String url;

    @Override protected void prepareIsolatedDatabase() {
        url = "jdbc:h2:mem:ledger_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
    }
    @Override protected Connection newConnection() throws Exception { return DriverManager.getConnection(url, "sa", ""); }
    @Override protected void dropIsolatedDatabase() { /* in-memory: vanishes when the last connection closes */ }
    @Override protected String fkViolationState() { return "23506"; }
    @Override protected String checkViolationState() { return "23513"; }
    @Override protected boolean skipLockedFillsTheBatchExactly() { return false; }
}
