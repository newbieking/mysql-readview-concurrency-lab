package com.newbieking.readviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.newbieking.readviewlab.support.DataLockInspector;
import com.newbieking.readviewlab.support.DataLockInspector.LockRecord;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class Case05_InnoDbDataLocksObservationTest extends BaseLabTest {

    private static final Logger log = LoggerFactory.getLogger(Case05_InnoDbDataLocksObservationTest.class);

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private DataLockInspector lockInspector;

    @Test
    @DisplayName("物理锁观测：普通 SELECT 零记录锁；主键 FOR UPDATE 持 REC_NOT_GAP 行锁；二级索引 RR FOR UPDATE 引入临键/间隙锁，RC 下退化为精确行锁")
    void observeSnapshotReadVsCurrentReadAndGapLocks() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 1. 普通 SELECT（快照读）-> 0 条 RECORD 锁
            List<LockRecord> snapshotLocks = holdTxAndInspect(pool, TransactionDefinition.ISOLATION_REPEATABLE_READ,
                    () -> jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = 100", String.class));
            log.info("[1. 普通 SELECT 快照读]\n{}", lockInspector.formatLocks(snapshotLocks));
            assertThat(snapshotLocks).isEmpty();

            // 2. 主键唯一等值 SELECT ... FOR UPDATE -> 精确记录锁 X,REC_NOT_GAP
            List<LockRecord> pkForUpdateLocks = holdTxAndInspect(pool, TransactionDefinition.ISOLATION_REPEATABLE_READ,
                    () -> jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = 100 FOR UPDATE", String.class));
            log.info("[2. 主键 FOR UPDATE]\n{}", lockInspector.formatLocks(pkForUpdateLocks));
            assertThat(pkForUpdateLocks).isNotEmpty();
            assertThat(pkForUpdateLocks).allMatch(l -> "X,REC_NOT_GAP".equals(l.lockMode()));

            // 3. 非唯一二级索引在 RR 下 FOR UPDATE -> 引入临键锁 X（含前间隙）及 supremum pseudo-record 尾部间隙锁
            List<LockRecord> secondaryIdxRrLocks = holdTxAndInspect(pool, TransactionDefinition.ISOLATION_REPEATABLE_READ,
                    () -> jdbcTemplate.queryForList("SELECT id FROM orders WHERE user_id = 1 FOR UPDATE", Long.class));
            log.info("[3. 二级索引 RR FOR UPDATE (含临键/间隙锁)]\n{}", lockInspector.formatLocks(secondaryIdxRrLocks));
            assertThat(secondaryIdxRrLocks).anyMatch(l ->
                    "idx_user_status".equals(l.indexName()) && "X".equals(l.lockMode()));
            assertThat(secondaryIdxRrLocks).anyMatch(l ->
                    "supremum pseudo-record".equals(l.lockData()));

            // 4. 同样的二级索引在 RC 下 FOR UPDATE -> 退化为纯记录锁 X,REC_NOT_GAP（无临键/间隙锁）
            List<LockRecord> secondaryIdxRcLocks = holdTxAndInspect(pool, TransactionDefinition.ISOLATION_READ_COMMITTED,
                    () -> jdbcTemplate.queryForList("SELECT id FROM orders WHERE user_id = 1 FOR UPDATE", Long.class));
            log.info("[4. 二级索引 RC FOR UPDATE (无间隙锁)]\n{}", lockInspector.formatLocks(secondaryIdxRcLocks));
            assertThat(secondaryIdxRcLocks).isNotEmpty();
            assertThat(secondaryIdxRcLocks).allMatch(l -> "X,REC_NOT_GAP".equals(l.lockMode()));
        } finally {
            pool.shutdownNow();
        }
    }

    private List<LockRecord> holdTxAndInspect(ExecutorService pool, int isolation, Runnable sqlAction) throws Exception {
        CountDownLatch txEntered = new CountDownLatch(1);
        CountDownLatch inspectionDone = new CountDownLatch(1);
        TransactionTemplate tt = new TransactionTemplate(txManager);
        tt.setIsolationLevel(isolation);

        Future<?> txFuture = pool.submit(() -> tt.executeWithoutResult(status -> {
            sqlAction.run();
            txEntered.countDown();
            await(inspectionDone);
        }));

        await(txEntered);
        try {
            return lockInspector.snapshotRecordLocks();
        } finally {
            inspectionDone.countDown();
            txFuture.get();
        }
    }
}
