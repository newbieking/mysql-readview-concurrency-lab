package com.newbieking.readviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.newbieking.readviewlab.service.AccountConcurrencyService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class Case02_LostUpdateTest extends BaseLabTest {

    @Autowired
    private AccountConcurrencyService accountService;

    @Test
    @DisplayName("示例 2（复现 Bug）：快照读算绝对值覆盖写导致丢失更新（100 扣 30 再扣 50，余额竟剩 50）")
    void staleSnapshotOverwriteCausesLostUpdate() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch aReadDone = new CountDownLatch(1);
        CountDownLatch bCommitted = new CountDownLatch(1);
        try {
            // 事务 A：读到 100 -> 等待 B 扣完 30 并提交 -> 基于旧快照 100 算 100-50=50 直接覆盖
            Future<Boolean> txA = pool.submit(() -> accountService.deductByStaleSnapshotOverwrite(1L, 50, () -> {
                aReadDone.countDown();
                await(bCommitted);
            }));

            // 事务 B：在 A 读完后扣 30（100 -> 70）并提交
            Future<Boolean> txB = pool.submit(() -> {
                await(aReadDone);
                boolean ok = accountService.deductByStaleSnapshotOverwrite(1L, 30, null);
                bCommitted.countDown();
                return ok;
            });

            assertThat(txB.get()).isTrue();
            assertThat(txA.get()).isTrue();
            // 正确余额应为 20，但事务 B 的 30 元扣款已被事务 A 静默抹除
            assertThat(accountService.queryBalance(1L)).isEqualTo(50);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("修复方案 1：条件相对更新 balance = balance - delta WHERE balance >= delta，余额准确为 20")
    void conditionalRelativeUpdatePreventsLostUpdate() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Boolean> txA = pool.submit(() -> accountService.deductByConditionalRelativeUpdate(1L, 50, () -> {
                ready.countDown();
                await(go);
            }));
            Future<Boolean> txB = pool.submit(() -> accountService.deductByConditionalRelativeUpdate(1L, 30, () -> {
                ready.countDown();
                await(go);
            }));

            await(ready);
            go.countDown();

            assertThat(txA.get()).isTrue();
            assertThat(txB.get()).isTrue();
            assertThat(accountService.queryBalance(1L)).isEqualTo(20);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("修复方案 2：单行版本号乐观锁（CAS），后写入者因版本过期被安全拦截")
    void optimisticVersionBlocksStaleOverwrite() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch aReadDone = new CountDownLatch(1);
        CountDownLatch bCommitted = new CountDownLatch(1);
        try {
            Future<Boolean> txA = pool.submit(() -> accountService.deductByOptimisticVersion(1L, 50, () -> {
                aReadDone.countDown();
                await(bCommitted);
            }));

            Future<Boolean> txB = pool.submit(() -> {
                await(aReadDone);
                boolean ok = accountService.deductByOptimisticVersion(1L, 30, null);
                bCommitted.countDown();
                return ok;
            });

            assertThat(txB.get()).isTrue();
            // 事务 A 的 version=0 已过期，affected_rows=0，避免覆盖
            assertThat(txA.get()).isFalse();
            assertThat(accountService.queryBalance(1L)).isEqualTo(70);
        } finally {
            pool.shutdownNow();
        }
    }
}
