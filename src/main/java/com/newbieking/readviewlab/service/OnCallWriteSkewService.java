package com.newbieking.readviewlab.service;

import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OnCallWriteSkewService {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate rrTxTemplate;

    public OnCallWriteSkewService(JdbcTemplate jdbcTemplate, PlatformTransactionManager txManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.rrTxTemplate = new TransactionTemplate(txManager);
        this.rrTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /**
     * 反例（示例 4）：两个事务各自快照读在岗人数，分别修改不同医生行，触发写偏斜（Write Skew）。
     */
    public boolean leaveShiftWithSnapshotRead(LocalDate shiftDate, String doctorName, Runnable afterCheckHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            Integer onCallCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM doctors WHERE shift_date = ? AND on_call = 1",
                    Integer.class, shiftDate);
            if (afterCheckHook != null) {
                afterCheckHook.run();
            }
            if (onCallCount == null || onCallCount <= 1) {
                return false;
            }
            jdbcTemplate.update(
                    "UPDATE doctors SET on_call = 0 WHERE shift_date = ? AND name = ?",
                    shiftDate, doctorName);
            return true;
        }));
    }

    /**
     * 反证：单行版本号乐观锁（CAS）无法解决写偏斜，因为两个事务更新的是互不相交的行。
     */
    public boolean leaveShiftWithSingleRowCas(LocalDate shiftDate, String doctorName, Runnable afterCheckHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            Integer onCallCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM doctors WHERE shift_date = ? AND on_call = 1",
                    Integer.class, shiftDate);
            Integer version = jdbcTemplate.queryForObject(
                    "SELECT version FROM doctors WHERE shift_date = ? AND name = ?",
                    Integer.class, shiftDate, doctorName);
            if (afterCheckHook != null) {
                afterCheckHook.run();
            }
            if (onCallCount == null || onCallCount <= 1 || version == null) {
                return false;
            }
            int rows = jdbcTemplate.update(
                    "UPDATE doctors SET on_call = 0, version = version + 1 WHERE shift_date = ? AND name = ? AND version = ?",
                    shiftDate, doctorName, version);
            return rows == 1;
        }));
    }

    /**
     * 修复方案：冲突实体化（Materializing Conflicts）——先对公共父行 shift_schedule 加排他行锁，
     * 再使用当前读检查在岗人数，将跨行并发收敛为单行互斥。
     */
    public boolean leaveShiftWithParentRowLock(LocalDate shiftDate, String doctorName, Runnable afterParentLockHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            Integer minOnCall = jdbcTemplate.queryForObject(
                    "SELECT min_on_call FROM shift_schedule WHERE shift_date = ? FOR UPDATE",
                    Integer.class, shiftDate);
            if (afterParentLockHook != null) {
                afterParentLockHook.run();
            }
            Integer onCallCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM doctors WHERE shift_date = ? AND on_call = 1 LOCK IN SHARE MODE",
                    Integer.class, shiftDate);
            int threshold = minOnCall == null ? 1 : minOnCall;
            if (onCallCount == null || onCallCount <= threshold) {
                return false;
            }
            jdbcTemplate.update(
                    "UPDATE doctors SET on_call = 0 WHERE shift_date = ? AND name = ?",
                    shiftDate, doctorName);
            return true;
        }));
    }

    public int countOnCall(LocalDate shiftDate) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctors WHERE shift_date = ? AND on_call = 1",
                Integer.class, shiftDate);
        return count == null ? 0 : count;
    }
}
