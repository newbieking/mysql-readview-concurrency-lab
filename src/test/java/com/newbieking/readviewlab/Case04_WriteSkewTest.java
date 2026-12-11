package com.newbieking.readviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.newbieking.readviewlab.service.OnCallWriteSkewService;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class Case04_WriteSkewTest extends BaseLabTest {

    private static final LocalDate SHIFT_DATE = LocalDate.of(2026, 12, 11);

    @Autowired
    private OnCallWriteSkewService onCallService;

    @Test
    @DisplayName("示例 4（复现 Bug）：两个事务各自快照读到 2 人在岗，分别改不同行，最终值班人数跌为 0")
    void snapshotReadAcrossRowsCausesWriteSkew() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothChecked = new CountDownLatch(2);
        try {
            Future<Boolean> alice = pool.submit(() -> onCallService.leaveShiftWithSnapshotRead(SHIFT_DATE, "Alice", () -> {
                bothChecked.countDown();
                await(bothChecked);
            }));
            Future<Boolean> bob = pool.submit(() -> onCallService.leaveShiftWithSnapshotRead(SHIFT_DATE, "Bob", () -> {
                bothChecked.countDown();
                await(bothChecked);
            }));

            assertThat(alice.get()).isTrue();
            assertThat(bob.get()).isTrue();
            // 业务规则要求至少 1 人值班，但写偏斜导致最终 0 人在岗
            assertThat(onCallService.countOnCall(SHIFT_DATE)).isEqualTo(0);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("反证：单行版本号乐观锁（CAS）对写偏斜完全无效，因为两个事务改的是不同的行")
    void singleRowOptimisticCasDoesNotPreventWriteSkew() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothChecked = new CountDownLatch(2);
        try {
            Future<Boolean> alice = pool.submit(() -> onCallService.leaveShiftWithSingleRowCas(SHIFT_DATE, "Alice", () -> {
                bothChecked.countDown();
                await(bothChecked);
            }));
            Future<Boolean> bob = pool.submit(() -> onCallService.leaveShiftWithSingleRowCas(SHIFT_DATE, "Bob", () -> {
                bothChecked.countDown();
                await(bothChecked);
            }));

            assertThat(alice.get()).isTrue();
            assertThat(bob.get()).isTrue();
            // 即使每行都加了 version CAS，依然双双提交，最终 0 人在岗
            assertThat(onCallService.countOnCall(SHIFT_DATE)).isEqualTo(0);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("修复方案：冲突实体化——锁定公共父行 shift_schedule，将跨行并发收敛为单行互斥")
    void materializingConflictViaParentRowLockPreventsWriteSkew() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Boolean> alice = pool.submit(() -> {
                ready.countDown();
                await(go);
                return onCallService.leaveShiftWithParentRowLock(SHIFT_DATE, "Alice", null);
            });
            Future<Boolean> bob = pool.submit(() -> {
                ready.countDown();
                await(go);
                return onCallService.leaveShiftWithParentRowLock(SHIFT_DATE, "Bob", null);
            });

            await(ready);
            go.countDown();

            boolean r1 = alice.get();
            boolean r2 = bob.get();
            // 必然只有 1 名医生成功下班，严格守住“至少 1 人在岗”的业务不变量
            assertThat(r1 ^ r2).isTrue();
            assertThat(onCallService.countOnCall(SHIFT_DATE)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
