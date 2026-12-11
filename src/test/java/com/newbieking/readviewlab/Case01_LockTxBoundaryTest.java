package com.newbieking.readviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.newbieking.readviewlab.service.OrderLockTxService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class Case01_LockTxBoundaryTest extends BaseLabTest {

    @Autowired
    private OrderLockTxService orderLockTxService;

    @Test
    @DisplayName("锁闭环前提下，lock { tx { select -> if -> update } } 严格串行，不会互相覆盖")
    void lockAroundTxIsSafeWhenAllWritersShareSameLock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 支付先完成并提交事务、释放锁
            boolean paid = orderLockTxService.payWithLockAroundTx(100L);
            assertThat(paid).isTrue();

            // 紧接着取消请求进锁后才开新事务，ReadView 必然能看到 PAID
            boolean cancelled = orderLockTxService.cancelWithLockAroundTx(100L, null);
            assertThat(cancelled).isFalse();
            assertThat(orderLockTxService.queryStatus(100L)).isEqualTo("PAID");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("示例 1（复现 Bug）：外层 @Transactional(RR) 先查无关表生成 ReadView，导致分布式锁彻底失效")
    void outerTxSnapshotOnUnrelatedTableBreaksDistributedLock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch configReadDone = new CountDownLatch(1);
        CountDownLatch paymentCommitted = new CountDownLatch(1);
        try {
            // 线程 A：外层 @Transactional(RR)，先查 sys_config 定格 ReadView，再等 B 支付完毕后抢锁取消
            Future<Boolean> cancelFuture = pool.submit(() -> orderLockTxService.cancelBrokenByOuterTxSnapshot(100L, () -> {
                configReadDone.countDown();
                await(paymentCommitted);
            }));

            // 线程 B：在 A 查完无关表后，拿同一把锁完成支付并提交事务、释放锁
            Future<Boolean> payFuture = pool.submit(() -> {
                await(configReadDone);
                boolean paid = orderLockTxService.payWithLockAroundTx(100L);
                paymentCommitted.countDown();
                return paid;
            });

            assertThat(payFuture.get()).isTrue();
            // 尽管 B 已提交且释放锁，A 进锁后快照读仍读到 UNPAID，把已支付订单覆盖成 CANCELLED！
            assertThat(cancelFuture.get()).isTrue();
            assertThat(orderLockTxService.queryStatus(100L)).isEqualTo("CANCELLED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("对照：外层事务改用 READ COMMITTED 时，锁内 SELECT 重建 ReadView，能读到最新 PAID")
    void outerRcTxRebuildsReadViewPerSelect() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch configReadDone = new CountDownLatch(1);
        CountDownLatch paymentCommitted = new CountDownLatch(1);
        try {
            Future<Boolean> cancelFuture = pool.submit(() -> orderLockTxService.cancelUnderOuterRcTx(100L, () -> {
                configReadDone.countDown();
                await(paymentCommitted);
            }));

            Future<Boolean> payFuture = pool.submit(() -> {
                await(configReadDone);
                boolean paid = orderLockTxService.payWithLockAroundTx(100L);
                paymentCommitted.countDown();
                return paid;
            });

            assertThat(payFuture.get()).isTrue();
            assertThat(cancelFuture.get()).isFalse();
            assertThat(orderLockTxService.queryStatus(100L)).isEqualTo("PAID");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("旁路写穿透与修复：存在绕过分布式锁的写入口时，WHERE 条件更新可兜底防止覆盖 PAID")
    void conditionalUpdateProtectsAgainstBypassWriter() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch snapshotTaken = new CountDownLatch(1);
        CountDownLatch bypassPaid = new CountDownLatch(1);
        try {
            // 线程 A：拿到锁并快照读到 UNPAID，在执行条件 UPDATE 前被旁路写入插队
            Future<Boolean> cancelFuture = pool.submit(() -> orderLockTxService.cancelWithDbConditionalUpdate(100L, () -> {
                snapshotTaken.countDown();
                await(bypassPaid);
            }));

            // 线程 B：绕过分布式锁直接将订单更新为 PAID
            Future<Integer> bypassFuture = pool.submit(() -> {
                await(snapshotTaken);
                int rows = orderLockTxService.payBypassingLock(100L);
                bypassPaid.countDown();
                return rows;
            });

            assertThat(bypassFuture.get()).isEqualTo(1);
            // UPDATE ... WHERE status = 'UNPAID' 走当前读，影响行数为 0，成功守住 PAID 状态
            assertThat(cancelFuture.get()).isFalse();
            assertThat(orderLockTxService.queryStatus(100L)).isEqualTo("PAID");
        } finally {
            pool.shutdownNow();
        }
    }
}
